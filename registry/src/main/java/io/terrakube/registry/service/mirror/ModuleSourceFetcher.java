package io.terrakube.registry.service.mirror;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Fetches the module source an upstream registry names and packs it as a zip with the module package at its root.
 *
 * <p>Sources that need no credentials are supported, in go-getter's address syntax:
 * <ul>
 *   <li>git over https from any host ({@code git::https://host/repo.git?ref=...}, and the {@code github.com/...},
 *   {@code bitbucket.org/...} shorthands). GitHub is fetched as GitHub's zip of the ref; other hosts with git.</li>
 *   <li>https archives: {@code .zip}, {@code .tar.gz}/{@code .tgz}, {@code .tar.bz2}/{@code .tbz2},
 *   or any URL with {@code ?archive=<type>}. (xz is left out: it needs a library the registry does not ship.)</li>
 * </ul>
 * Anything that needs credentials (ssh, {@code s3::}, {@code gcs::}) is refused: the location comes from the
 * upstream, and the registry must never use its own keys or cloud identity on an address someone else chose.
 * Mercurial and local paths are refused too. Symbolic links and submodules are refused, as for published modules.
 */
@Slf4j
class ModuleSourceFetcher {

    enum Kind { GITHUB, GIT, ARCHIVE }

    /** A parsed module source. {@code archive} is the archive type for ARCHIVE, the ref for git sources. */
    record Source(Kind kind, URI url, String ref, String archive, String subdir) {
    }

    private static final Pattern FORCED = Pattern.compile("^([A-Za-z0-9]+)::(.*)$");
    private static final Pattern SAFE_REF = Pattern.compile("[A-Za-z0-9._/-]{1,200}");
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{7,40}");
    private static final Pattern GITHUB_PATH = Pattern.compile("^/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?/?$");
    private static final Map<String, String> EXTENSIONS = new LinkedHashMap<>();
    private static final Set<String> GIT_PARAMETERS = Set.of("ref", "depth");

    static {
        EXTENSIONS.put(".tar.gz", "tar.gz");
        EXTENSIONS.put(".tgz", "tar.gz");
        EXTENSIONS.put(".tar.bz2", "tar.bz2");
        EXTENSIONS.put(".tbz2", "tar.bz2");
        EXTENSIONS.put(".zip", "zip");
    }

    private final MirrorDownloadGuard guard;
    private final MirrorProperties properties;
    /** Where GitHub archives are downloaded from. Replaced in tests. */
    URI github = URI.create("https://github.com/");

    ModuleSourceFetcher(MirrorDownloadGuard guard, MirrorProperties properties) {
        this.guard = guard;
        this.properties = properties;
    }

    /** Parses a module source address. Relative locations are resolved against the download URL. */
    static Source parse(String location, URI downloadUrl) {
        String address = location.trim();
        String forced = null;
        var forcedMatch = FORCED.matcher(address);
        if (forcedMatch.matches()) {
            forced = forcedMatch.group(1).toLowerCase(Locale.ROOT);
            address = forcedMatch.group(2);
            if (!forced.equals("git")) {
                throw unsupported(location, "the " + forced + ":: getter is not supported");
            }
        }
        if (address.startsWith("git@") || address.startsWith("ssh://")) {
            throw unsupported(location, "ssh sources need credentials");
        }
        boolean shorthand = false;
        if (address.startsWith("github.com/") || address.startsWith("bitbucket.org/")) {
            address = "https://" + address;
            shorthand = true;
        }
        if (!address.contains("://")) {
            // The registry protocol resolves a location without a scheme against the download URL, as the CLI
            // does; with a forced getter it would be a local path.
            if (forced != null) {
                throw unsupported(location, "local paths are not supported");
            }
            try {
                address = downloadUrl.resolve(address).toString();
            } catch (IllegalArgumentException e) {
                throw unsupported(location, "the address is not a valid URL");
            }
        }

        // go-getter's "url//subdir?query": the subdirectory sits between the path's "//" and the query.
        String query = "";
        int queryStart = address.indexOf('?');
        if (queryStart >= 0) {
            query = address.substring(queryStart + 1);
            address = address.substring(0, queryStart);
        }
        String subdir = "";
        int schemeEnd = address.indexOf("://") + 3;
        int subdirStart = address.indexOf("//", schemeEnd);
        if (subdirStart >= 0) {
            subdir = address.substring(subdirStart + 2);
            address = address.substring(0, subdirStart);
        }
        subdir = checkSubdir(location, subdir);

        URI url;
        try {
            url = new URI(address);
        } catch (URISyntaxException e) {
            throw unsupported(location, "the address is not a valid URL");
        }
        if (!"https".equalsIgnoreCase(url.getScheme()) && !"http".equalsIgnoreCase(url.getScheme())) {
            throw unsupported(location, "only https sources are supported");
        }
        if (url.getHost() == null || url.getUserInfo() != null) {
            throw unsupported(location, "the address has no host, or carries credentials");
        }

        Map<String, String> parameters = parameters(location, query);
        boolean git = "git".equals(forced) || shorthand;
        if (git) {
            for (String name : parameters.keySet()) {
                if (!GIT_PARAMETERS.contains(name)) {
                    throw unsupported(location, "the git parameter " + name + " is not supported");
                }
            }
            String ref = parameters.getOrDefault("ref", "HEAD");
            if (!SAFE_REF.matcher(ref).matches() || ref.contains("..") || ref.startsWith("-")) {
                throw unsupported(location, "the ref is not supported");
            }
            var githubPath = GITHUB_PATH.matcher(url.getPath());
            if ("github.com".equalsIgnoreCase(url.getHost()) && githubPath.matches()) {
                URI repository = URI.create("https://github.com/" + githubPath.group(1) + "/" + githubPath.group(2));
                return new Source(Kind.GITHUB, repository, ref, null, subdir);
            }
            return new Source(Kind.GIT, url, ref, null, subdir);
        }

        String archive = parameters.remove("archive");
        if (archive == null) {
            String path = url.getPath().toLowerCase(Locale.ROOT);
            archive = EXTENSIONS.entrySet().stream().filter(entry -> path.endsWith(entry.getKey()))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        } else if (!EXTENSIONS.containsValue(archive)) {
            throw unsupported(location, "the archive type " + archive + " is not supported");
        }
        if (archive == null) {
            throw unsupported(location, "an http source must be an archive (or use git::)");
        }
        if (!parameters.isEmpty()) {
            // Other parameters belong to the download URL itself (a signed URL, say): keep them byte for byte.
            String kept = String.join("&", java.util.Arrays.stream(query.split("&"))
                    .filter(pair -> !pair.equals("archive") && !pair.startsWith("archive=")).toList());
            url = URI.create(url + "?" + kept);
        }
        return new Source(Kind.ARCHIVE, url, null, archive, subdir);
    }

    /** Fetches the source into {@code target} as a zip with the module package at its root. */
    void fetch(Source source, Path target) throws IOException {
        long maxBytes = properties.getMaxArchiveSizeMb() * 1024 * 1024;
        Path work = Files.createTempDirectory("module-mirror");
        try {
            switch (source.kind()) {
                case GITHUB -> {
                    Path archive = work.resolve("archive.zip");
                    URI repository = source.url();
                    guard.download(github.resolve(repository.getPath().substring(1) + "/archive/" + source.ref() + ".zip"),
                            archive, maxBytes);
                    repackZip(archive, target, true, source.subdir(), maxBytes);
                }
                case ARCHIVE -> {
                    Path archive = work.resolve("archive");
                    guard.download(source.url(), archive, maxBytes);
                    if (source.archive().equals("zip")) {
                        repackZip(archive, target, false, source.subdir(), maxBytes);
                    } else {
                        repackTar(archive, source.archive(), target, source.subdir(), maxBytes);
                    }
                }
                case GIT -> {
                    guard.check(source.url());
                    zipFromGit(source.url().toString(), source.ref(), work.resolve("repo"), target, source.subdir(), maxBytes);
                }
            }
        } finally {
            FileUtils.deleteQuietly(work.toFile());
        }
    }

    /**
     * Fetches one ref of a git repository and writes its tree into a zip, straight from the git objects, so no
     * working tree is ever written. Redirects are not followed: the host was checked before the fetch.
     * Package-private so tests can use a file:// repository.
     */
    void zipFromGit(String url, String ref, Path repositoryDir, Path target, String subdir, long maxBytes) throws IOException {
        int timeout = (int) Math.min(Integer.MAX_VALUE, properties.getDownloadTimeoutSeconds());
        try (Git git = Git.init().setBare(true).setDirectory(repositoryDir.toFile()).call()) {
            Repository repository = git.getRepository();
            StoredConfig config = repository.getConfig();
            config.setString("http", null, "followRedirects", "false");
            config.save();

            Collection<Ref> remote = git.lsRemote().setRemote(url).setHeads(true).setTags(true).setTimeout(timeout).call();
            Optional<String> remoteRef = matchRef(remote, ref);
            ObjectId commitId;
            if (remoteRef.isPresent()) {
                git.fetch().setRemote(url).setRefSpecs(new RefSpec("+" + remoteRef.get() + ":refs/mirror/source"))
                        .setDepth(1).setTimeout(timeout).call();
                commitId = repository.resolve("refs/mirror/source^{commit}");
            } else if (SHA.matcher(ref).matches()) {
                // A commit that no branch or tag points at: fetch everything and look it up.
                git.fetch().setRemote(url).setRefSpecs(new RefSpec("+refs/heads/*:refs/mirror/heads/*"),
                        new RefSpec("+refs/tags/*:refs/mirror/tags/*")).setTimeout(timeout).call();
                commitId = repository.resolve(ref + "^{commit}");
            } else {
                throw new MirrorUpstreamException("Ref " + ref + " is not in " + url);
            }
            if (commitId == null) {
                throw new MirrorUpstreamException("Ref " + ref + " is not in " + url);
            }
            writeTree(repository, commitId, target, subdir, maxBytes);
        } catch (GitAPIException e) {
            throw new MirrorUpstreamException("Failed fetching " + ref + " from " + url + ": " + e.getMessage(), e);
        }
    }

    private static Optional<String> matchRef(Collection<Ref> remote, String ref) {
        if (ref.equals("HEAD")) {
            return Optional.of(Constants.HEAD);
        }
        for (String candidate : new String[] {Constants.R_TAGS + ref, Constants.R_HEADS + ref}) {
            if (remote.stream().anyMatch(r -> r.getName().equals(candidate))) {
                return Optional.of(candidate);
            }
        }
        if (SHA.matcher(ref).matches()) {
            String sha = ref.toLowerCase(Locale.ROOT);
            // The public registries name tag commits by id; a shallow fetch of that tag is enough.
            return remote.stream().filter(r -> startsWith(r.getPeeledObjectId(), sha) || startsWith(r.getObjectId(), sha))
                    .map(Ref::getName).findFirst();
        }
        return Optional.empty();
    }

    private static boolean startsWith(ObjectId id, String sha) {
        return id != null && id.name().startsWith(sha);
    }

    private static void writeTree(Repository repository, ObjectId commitId, Path target, String subdir, long maxBytes)
            throws IOException {
        long written = 0;
        boolean subdirFound = subdir.isEmpty();
        try (RevWalk revWalk = new RevWalk(repository);
             TreeWalk treeWalk = new TreeWalk(repository);
             ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(target))) {
            RevCommit commit = revWalk.parseCommit(commitId);
            treeWalk.addTree(commit.getTree());
            treeWalk.setRecursive(true);
            while (treeWalk.next()) {
                String path = treeWalk.getPathString();
                FileMode mode = treeWalk.getFileMode(0);
                if (mode == FileMode.SYMLINK) {
                    throw new MirrorUpstreamException("Module source contains a symbolic link, which is not allowed: " + path);
                }
                if (mode == FileMode.GITLINK) {
                    throw new MirrorUpstreamException("Module source contains a git submodule, which is not supported: " + path);
                }
                if (!subdirFound && path.startsWith(subdir + "/")) {
                    subdirFound = true;
                }
                ObjectLoader loader = repository.open(treeWalk.getObjectId(0));
                written += loader.getSize();
                if (written > maxBytes) {
                    throw new MirrorUpstreamException("Module source is larger than " + maxBytes + " bytes");
                }
                out.putNextEntry(new ZipEntry(path));
                loader.copyTo(out);
                out.closeEntry();
            }
        }
        if (!subdirFound) {
            throw new MirrorUpstreamException("Module subdirectory " + subdir + " is not in the source");
        }
    }

    /**
     * Copies a zip into the target zip, dropping its single top-level folder when {@code stripTop} (GitHub
     * archives). Every entry must stay inside the root, and the uncompressed total is capped (zip bombs).
     */
    static void repackZip(Path archive, Path target, boolean stripTop, String subdir, long maxBytes) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(archive));
             Repacker out = new Repacker(target, stripTop, subdir, maxBytes)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                out.add(entry.getName(), entry.isDirectory(), in);
            }
        }
    }

    static void repackTar(Path archive, String type, Path target, String subdir, long maxBytes) throws IOException {
        try (InputStream file = Files.newInputStream(archive);
             InputStream decompressed = switch (type) {
                 case "tar.gz" -> new GzipCompressorInputStream(file);
                 case "tar.bz2" -> new BZip2CompressorInputStream(file);
                 default -> throw new MirrorUpstreamException("Unsupported archive type " + type);
             };
             TarArchiveInputStream in = new TarArchiveInputStream(decompressed);
             Repacker out = new Repacker(target, false, subdir, maxBytes)) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.isSymbolicLink() || entry.isLink()) {
                    throw new MirrorUpstreamException("Module archive contains a link, which is not allowed: " + entry.getName());
                }
                if (!entry.isFile() && !entry.isDirectory()) {
                    continue;
                }
                out.add(entry.getName(), entry.isDirectory(), in);
            }
        }
    }

    /** Writes checked entries into the target zip. */
    private static final class Repacker implements AutoCloseable {
        private final ZipOutputStream out;
        private final boolean stripTop;
        private final String subdir;
        private final long maxBytes;
        private String top;
        private boolean subdirFound;
        private boolean any;
        private long written;

        Repacker(Path target, boolean stripTop, String subdir, long maxBytes) throws IOException {
            this.out = new ZipOutputStream(Files.newOutputStream(target));
            this.stripTop = stripTop;
            this.subdir = subdir;
            this.subdirFound = subdir.isEmpty();
            this.maxBytes = maxBytes;
        }

        void add(String rawName, boolean directory, InputStream content) throws IOException {
            String name = rawName.replace('\\', '/');
            while (name.startsWith("./")) {
                name = name.substring(2);
            }
            if (name.startsWith("/") || name.contains(":")) {
                throw new MirrorUpstreamException("Module archive entry has an absolute path: " + rawName);
            }
            if (stripTop) {
                int slash = name.indexOf('/');
                if (slash <= 0) {
                    throw new MirrorUpstreamException("Module archive entry outside its top-level folder: " + rawName);
                }
                String entryTop = name.substring(0, slash + 1);
                if (top == null) {
                    top = entryTop;
                } else if (!top.equals(entryTop)) {
                    throw new MirrorUpstreamException("Module archive has more than one top-level folder");
                }
                name = name.substring(slash + 1);
            }
            if (name.isEmpty()) {
                return;
            }
            for (String part : name.split("/")) {
                if (part.equals("..")) {
                    throw new MirrorUpstreamException("Module archive entry escapes its folder: " + rawName);
                }
            }
            if (!subdirFound && (name.equals(subdir + "/") || name.startsWith(subdir + "/"))) {
                subdirFound = true;
            }
            any = true;
            out.putNextEntry(new ZipEntry(directory && !name.endsWith("/") ? name + "/" : name));
            if (!directory) {
                written += copy(content, out, maxBytes - written);
            }
            out.closeEntry();
        }

        private static long copy(InputStream in, OutputStream out, long remaining) throws IOException {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > remaining) {
                    throw new MirrorUpstreamException("Module archive is larger than the size cap once extracted");
                }
                out.write(buffer, 0, read);
            }
            return total;
        }

        @Override
        public void close() throws IOException {
            out.close();
            if (!any) {
                throw new MirrorUpstreamException("Module archive is empty");
            }
            if (!subdirFound) {
                throw new MirrorUpstreamException("Module subdirectory " + subdir + " is not in the archive");
            }
        }
    }

    private static String checkSubdir(String location, String subdir) {
        String clean = subdir;
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.startsWith("/") || clean.contains("\\") || clean.contains("\0") || clean.contains("*")) {
            throw unsupported(location, "the subdirectory is not supported");
        }
        for (String part : clean.split("/")) {
            if (part.equals("..") || part.equals(".")) {
                throw unsupported(location, "the subdirectory leaves the package");
            }
        }
        return clean;
    }

    private static Map<String, String> parameters(String location, String query) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (query.isEmpty()) {
            return parameters;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String name = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
            String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            if (parameters.put(name, value) != null) {
                throw unsupported(location, "the parameter " + name + " is repeated");
            }
        }
        return parameters;
    }

    private static MirrorUpstreamException unsupported(String location, String reason) {
        return new MirrorUpstreamException("Unsupported module source " + location + ": " + reason);
    }
}
