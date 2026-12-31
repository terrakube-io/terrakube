package io.terrakube.registry.service.git;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.ProxyOptions;
import com.azure.core.http.netty.NettyAsyncHttpClientBuilder;
import com.azure.identity.DefaultAzureCredential;
import com.azure.identity.DefaultAzureCredentialBuilder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportConfigCallback;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import io.terrakube.common.ssh.JGitSshDefaults;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.zeroturnaround.zip.ZipUtil;
import org.zeroturnaround.zip.extra.AsiExtraField;
import org.zeroturnaround.zip.extra.ExtraFieldUtils;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.net.InetSocketAddress;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Slf4j
@Service
public class GitServiceImpl implements GitService {

    private static final String GIT_DIRECTORY = "/.terraform-spring-boot/git/";
    private static final String SSH_REGISTRY_FOLDER = "%s/.terraform-spring-boot/ssh/registry/%s";
    private static final String SSH_REGISTRY_DIRECTORY = SSH_REGISTRY_FOLDER + "/id_%s";

    static final int DEFAULT_GIT_TIMEOUT_SECONDS = 120;

    // Verifies the git server's host key on SSH clones (GHSA-rm8m-crfj-q73q).
    private final ServerKeyDatabase serverKeyDatabase;
    // JGit waits forever on a silent connection by default.
    private final int gitTimeoutSeconds;

    public GitServiceImpl(ServerKeyDatabase serverKeyDatabase) {
        this(serverKeyDatabase, DEFAULT_GIT_TIMEOUT_SECONDS);
    }

    @Autowired
    public GitServiceImpl(ServerKeyDatabase serverKeyDatabase,
            @Value("${io.terrakube.registry.git.timeoutSeconds:" + DEFAULT_GIT_TIMEOUT_SECONDS + "}") int gitTimeoutSeconds) {
        this.serverKeyDatabase = Objects.requireNonNull(serverKeyDatabase, "serverKeyDatabase");
        this.gitTimeoutSeconds = gitTimeoutSeconds;
    }

    @Override
    public void withModuleZip(ModuleVersionDownload download, ModuleZipHandler handler) throws IOException {
        String repository = download.repository();
        String vcsType = download.vcsType();
        String vcsConnectionType = download.vcsConnectionType();
        String accessToken = download.accessToken();
        String tagPrefix = download.tagPrefix();
        String folder = download.folder();
        String userHomeDirectory = FileUtils.getUserDirectoryPath();
        String tempFolder = UUID.randomUUID().toString();
        String gitRepositoryPath = userHomeDirectory.concat(
                FilenameUtils.separatorsToSystem(
                        GIT_DIRECTORY + "/" + tempFolder));
        File gitCloneRoot = new File(gitRepositoryPath);
        // Next to the clone rather than inside it, so packing the clone root never includes the zip itself
        File moduleZip = new File(gitRepositoryPath + ".zip");
        try {
            String gitTag = download.gitTag();
            String correctTag = (gitTag != null && !gitTag.isEmpty())
                    ? gitTag
                    : validateCorrectTag(download.version(), repository, vcsType, vcsConnectionType, accessToken, tempFolder, tagPrefix);

            log.info("Cloning {} using {}", repository, correctTag);

            CredentialsProvider credentialsProvider = setupCredentials(vcsType, vcsConnectionType, accessToken);
            TransportConfigCallback transportConfigCallback = setupTransportConfigCallback(vcsType, accessToken, tempFolder);

            // Only the tag's tree is packaged, so fetch just that ref at depth 1 instead of every branch and tag
            CloneCommand cloneCommand = Git.cloneRepository()
                    .setURI(repository)
                    .setDirectory(gitCloneRoot)
                    .setBranch("refs/tags/" + correctTag)
                    .setBranchesToClone(List.of("refs/tags/" + correctTag))
                    .setNoTags()
                    .setDepth(1)
                    .setTimeout(gitTimeoutSeconds);

            if (credentialsProvider != null) {
                cloneCommand.setCredentialsProvider(credentialsProvider);
            }

            if (transportConfigCallback != null) {
                cloneCommand.setTransportConfigCallback(transportConfigCallback);
            }

            try (Git checkout = cloneCommand.call()) {
                if (download.expectedObjectId() != null) {
                    verifyTag(checkout, correctTag, download.expectedObjectId());
                }
                log.info("Clone of {} completed", repository);
            } catch (GitAPIException ex) {
                throw new ModuleCheckoutException(ex);
            }

            deleteGitMetadata(new File(gitCloneRoot, ".git"));

            File gitCloneRepository = gitCloneRoot;
            if (folder != null && !folder.isEmpty()) {
                if (folder.contains("\\") || folder.contains("\0")) {
                    throw new InvalidModuleSourceException(String.format("Module folder %s is invalid", folder));
                }
                String sanitizedFolder = FilenameUtils.separatorsToSystem(folder);
                File candidate = new File(gitCloneRoot, sanitizedFolder);
                Path canonicalRoot = gitCloneRoot.toPath().toRealPath();
                Path canonicalCandidate = Files.exists(candidate.toPath())
                        ? candidate.toPath().toRealPath()
                        : candidate.getCanonicalFile().toPath();
                if (!canonicalCandidate.startsWith(canonicalRoot)) {
                    throw new InvalidModuleSourceException(String.format("Module folder %s is outside the repository", folder));
                }
                if (!Files.isDirectory(canonicalCandidate)) {
                    throw new InvalidModuleSourceException(String.format("Module folder %s does not exist in the repository", folder));
                }
                gitCloneRepository = canonicalCandidate.toFile();
            }

            rejectSymbolicLinks(gitCloneRepository.toPath());
            if (download.expectedObjectId() == null) {
                ZipUtil.pack(gitCloneRepository, moduleZip);
            } else {
                packTagTree(gitCloneRepository.toPath(), moduleZip.toPath());
            }
            handler.accept(moduleZip);
        } finally {
            FileUtils.deleteQuietly(gitCloneRoot);
            FileUtils.deleteQuietly(moduleZip);
            // SSH private keys are written per download and must not outlive it.
            FileUtils.deleteQuietly(new File(String.format(SSH_REGISTRY_FOLDER, userHomeDirectory, tempFolder)));
        }
    }

    // Git metadata is never part of the module, and is most of the archive size
    void deleteGitMetadata(File metadata) throws IOException {
        // JGit's background GC can remove gc.log.lock between listing and deletion.
        // Missing entries are fine. Any failure to remove the directory must stop packaging.
        org.eclipse.jgit.util.FileUtils.delete(metadata,
                org.eclipse.jgit.util.FileUtils.RECURSIVE | org.eclipse.jgit.util.FileUtils.SKIP_MISSING);
    }

    // ls-remote records the tag object for annotated tags and the commit for lightweight tags.
    // Prove both the ref identity and the checked-out tree before packaging bytes for another org.
    static void verifyTag(Git checkout, String name, String expectedObjectId) throws IOException {
        var repository = checkout.getRepository();
        Ref ref = repository.exactRef("refs/tags/" + name);
        if (ref == null || ref.getObjectId() == null || !ref.getObjectId().name().equals(expectedObjectId)) {
            throw new InvalidModuleSourceException("The module tag changed after the version check");
        }
        Ref peeled = repository.getRefDatabase().peel(ref);
        var commit = peeled.getPeeledObjectId() == null ? ref.getObjectId() : peeled.getPeeledObjectId();
        if (!commit.equals(repository.resolve("HEAD"))) {
            throw new InvalidModuleSourceException("The module checkout does not match its tag");
        }
    }

    // A per-replica single-flight cache cannot exclude two writers in different pods. Make the
    // same verified tree produce the same ZIP regardless of checkout time, list order and umask.
    static void packTagTree(Path root, Path output) throws IOException {
        try (var paths = Files.walk(root);
                var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
            var files = paths.skip(1).sorted().iterator();
            while (files.hasNext()) {
                Path file = files.next();
                boolean directory = Files.isDirectory(file);
                String path = root.relativize(file).toString().replace(File.separatorChar, '/');
                var entry = new ZipEntry(directory ? path + "/" : path);
                entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
                // Keep the zt-zip Unix permission format and the executable bit from Git.
                var permissions = new AsiExtraField();
                permissions.setDirectory(directory);
                permissions.setMode(directory || Files.isExecutable(file) ? 0755 : 0644);
                entry.setExtra(ExtraFieldUtils.mergeLocalFileDataData(List.of(permissions)));
                zip.putNextEntry(entry);
                if (!directory) {
                    Files.copy(file, zip);
                }
                zip.closeEntry();
            }
        }
    }

    private static void rejectSymbolicLinks(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new InvalidModuleSourceException(
                            "Module repository contains a symbolic link, which is not allowed: " + root.relativize(dir));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new InvalidModuleSourceException(
                            "Module repository contains a symbolic link, which is not allowed: " + root.relativize(file));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    CredentialsProvider setupCredentials(String vcsType, String vcsConnectionType, String accessToken) {
        CredentialsProvider credentialsProvider = null;
        // AZURE_SP_MI never stores an access token; it mints one from the environment on every call
        if ("AZURE_SP_MI".equals(vcsType))
            return new UsernamePasswordCredentialsProvider("dummy", getAzureDefaultToken());
        if (accessToken == null || accessToken.isEmpty())
            return null;
        switch (vcsType) {
            case "GITHUB":
                if (vcsConnectionType != null && vcsConnectionType.equals("OAUTH"))
                    credentialsProvider = new UsernamePasswordCredentialsProvider(accessToken, "");
                else
                    credentialsProvider = new UsernamePasswordCredentialsProvider("x-access-token", accessToken);
                break;
            case "BITBUCKET":
                credentialsProvider = new UsernamePasswordCredentialsProvider("x-token-auth", accessToken);
                break;
            case "GITLAB":
                credentialsProvider = new UsernamePasswordCredentialsProvider("oauth2", accessToken);
                break;
            case "AZURE_DEVOPS":
                credentialsProvider = new UsernamePasswordCredentialsProvider("dummy", accessToken);
                break;
            default:
                credentialsProvider = null;
                break;
        }
        return credentialsProvider;
    }

    public String getAzureDefaultToken() {
        log.info("Getting Azure Default Token");
        String AZURE_DEVOPS_SCOPE = "499b84ac-1321-427f-aa17-267ca6975798/.default"; // Azure DevOps scope
        try {
            DefaultAzureCredentialBuilder credentialBuilder = new DefaultAzureCredentialBuilder();

            String proxyHost = System.getProperty("http.proxyHost");
            String proxyPort = System.getProperty("http.proxyPort");
            if (proxyHost != null && !proxyHost.isEmpty() && proxyPort != null && !proxyPort.isEmpty()) {
                ProxyOptions proxyOptions = new ProxyOptions(
                        ProxyOptions.Type.HTTP,
                        new InetSocketAddress(
                                proxyHost,
                                Integer.parseInt(proxyPort)
                        )
                );

                String proxyUser = System.getProperty("http.proxyUser");
                String proxyPassword = System.getProperty("http.proxyPassword");
                if (proxyUser != null && !proxyUser.isEmpty() && proxyPassword != null && !proxyPassword.isEmpty()) {

                    proxyOptions.setCredentials(
                            proxyUser,
                            proxyPassword
                    );
                }
                credentialBuilder.httpClient(
                        new NettyAsyncHttpClientBuilder().proxy(proxyOptions).build()
                );
            }

            DefaultAzureCredential credential = credentialBuilder.build();
            TokenRequestContext requestContext = new TokenRequestContext()
                    .setScopes(Collections.singletonList(AZURE_DEVOPS_SCOPE));
            AccessToken accessToken = credential.getToken(requestContext).block();
            if (accessToken == null || accessToken.getToken() == null) {
                throw new Exception("Failed to acquire Azure Managed Identity token. Check your environment configuration.");
            }
            return accessToken.getToken();
        } catch (Exception ex) {
            log.error("Error getting Azure Default Token: {}", ex.getMessage());
            return "";
        }
    }

    private String validateCorrectTag(String originalTag, String repository, String vcsType, String vcsConnectionType, String accessToken,
            String folderName, String tagPrefix) {
        List<String> versionList = new ArrayList<>();
        String finalTag = (tagPrefix == null ? "" : tagPrefix) + originalTag;
        log.info("Checking if tag {} exists in repository {}", finalTag, repository);
        Map<String, Ref> tags = null;
        try {
            tags = Git.lsRemoteRepository()
                    .setTags(true)
                    .setRemote(repository)
                    .setCredentialsProvider(setupCredentials(vcsType, vcsConnectionType, accessToken))
                    .setTransportConfigCallback(setupTransportConfigCallback(vcsType, accessToken, folderName))
                    .setTimeout(gitTimeoutSeconds)
                    .callAsMap();
        } catch (GitAPIException e) {
            throw new RuntimeException(e);
        }
        tags.forEach((key, value) -> {
            versionList.add(key.replace("refs/tags/", ""));
        });

        log.debug("Current repository tags {}", versionList);

        if (versionList.contains((tagPrefix == null ? "" : tagPrefix) + "v" + originalTag)) {
            finalTag = (tagPrefix == null ? "" : tagPrefix) + "v" + originalTag;
            log.info("Tag with letter v exists: {}", finalTag);
        } else if (versionList.contains((tagPrefix == null ? "" : tagPrefix) + originalTag)) {
            finalTag = (tagPrefix == null ? "" : tagPrefix) + originalTag;
            log.info("Tag without letter v exists: {}", finalTag);
        } else {
            log.info("Tag {} does not exist", finalTag);
            throw new RuntimeException(
                    String.format("Tag %s does not exist in repository %s", finalTag, repository));
        }

        return finalTag;
    }

    private TransportConfigCallback setupTransportConfigCallback(String vcsType, String privateKey, String folderName) {
        if (vcsType.startsWith("SSH")) {
            SshdSessionFactory registrySshFactory = JGitSshDefaults.builder(serverKeyDatabase)
                    .setPreferredAuthentications("publickey")
                    .setSshDirectory(generateRegistrySshFolder(vcsType, privateKey, folderName))
                    .build(new JGitKeyCache());
            return transport -> {
                ((SshTransport) transport).setSshSessionFactory(registrySshFactory);
            };
        } else {
            return null;
        }
    }

    private File generateRegistrySshFolder(String vcsType, String privateKey, String folderName) {
        String sshFileName = vcsType.split("~")[1];
        String sshFilePath = String.format(SSH_REGISTRY_DIRECTORY, FileUtils.getUserDirectoryPath(), folderName,
                sshFileName);
        File sshFile = new File(sshFilePath);
        log.info("Creating new SSH folder for registry {}", sshFilePath);
        try {
            FileUtils.forceMkdirParent(sshFile);
            FileUtils.writeStringToFile(sshFile, privateKey, Charset.defaultCharset());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return sshFile.getParentFile();
    }

}
