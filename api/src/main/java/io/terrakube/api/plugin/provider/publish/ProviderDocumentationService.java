package io.terrakube.api.plugin.provider.publish;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.state.SizeLimitedInputStream;
import io.terrakube.api.repository.ProviderDocumentationPageRepository;
import io.terrakube.api.repository.ProviderDocumentationRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentationKind;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentationPage;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads the documentation of a hosted provider version from a zip of its documentation directory, in the layout the
 * standard documentation tooling generates, and replaces the version's set in one transaction.
 *
 * <p>Every entry is read through a bounded stream, so neither a large nor a highly compressed entry can exceed the
 * limits. Frontmatter is parsed with SnakeYAML's safe constructor and alias limits. A page that fails a check is skipped
 * with a reason; the upload fails only when the whole set is over a limit or holds no page.
 */
@Slf4j
@Service
public class ProviderDocumentationService {

    private static final Pattern SLUG = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,254}");
    private static final int MAX_TITLE = 255;
    private static final int MAX_SUBCATEGORY = 255;
    private static final int MAX_DESCRIPTION = 1024;
    private static final Map<String, ProviderDocumentationKind> DIRECTORIES = Map.of(
            "resources", ProviderDocumentationKind.resource,
            "r", ProviderDocumentationKind.resource,
            "data-sources", ProviderDocumentationKind.data_source,
            "d", ProviderDocumentationKind.data_source,
            "ephemeral-resources", ProviderDocumentationKind.ephemeral_resource,
            "list-resources", ProviderDocumentationKind.list_resource,
            "actions", ProviderDocumentationKind.action,
            "functions", ProviderDocumentationKind.function,
            "guides", ProviderDocumentationKind.guide);
    private static final String[] EXTENSIONS = {".html.markdown", ".html.md", ".markdown", ".md"};

    public record Skipped(String file, String reason) {
    }

    public record Result(boolean replaced, int pageCount, long totalBytes, List<Skipped> skipped) {
    }

    record Page(ProviderDocumentationKind kind, String slug, String title, String subcategory, String description,
                String content) {
    }

    record Parsed(List<Page> pages, long totalBytes, List<Skipped> skipped) {
    }

    private final ProviderVersionRepository versionRepository;
    private final ProviderDocumentationRepository documentationRepository;
    private final ProviderDocumentationPageRepository pageRepository;
    private final ProviderPublishEventRecorder eventRecorder;
    private final ProviderPublishProperties properties;
    private final TransactionTemplate transaction;
    private final ObjectMapper objectMapper;

    public ProviderDocumentationService(ProviderVersionRepository versionRepository,
                                        ProviderDocumentationRepository documentationRepository,
                                        ProviderDocumentationPageRepository pageRepository,
                                        ProviderPublishEventRecorder eventRecorder,
                                        ProviderPublishProperties properties,
                                        PlatformTransactionManager transactionManager,
                                        ObjectMapper objectMapper) {
        this.versionRepository = versionRepository;
        this.documentationRepository = documentationRepository;
        this.pageRepository = pageRepository;
        this.eventRecorder = eventRecorder;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.objectMapper = objectMapper;
    }

    /** The largest archive accepted, checked against Content-Length before anything is read. */
    public long archiveLimit() {
        return properties.getMaxDocumentationSizeBytes();
    }

    public Result publish(Provider provider, String versionNumber, InputStream body) {
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), versionNumber)
                .orElseThrow(() -> versionNotFound(provider, versionNumber));
        refuseRemoved(version);
        Path archive = spool(body);
        Parsed parsed;
        try {
            parsed = parse(archive);
        } finally {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException e) {
                log.warn("Could not delete temporary documentation archive {}: {}", archive, e.getMessage());
            }
        }
        if (parsed.pages().isEmpty()) {
            throw ProviderPublishException.unprocessable("no_documentation_pages", "The archive holds no "
                    + "documentation page. Zip the docs directory: index.md, resources/*.md, data-sources/*.md, "
                    + "guides/*.md and so on.", null);
        }
        String navigation = navigation(parsed.pages());
        Boolean replaced = transaction.execute(status -> replace(provider, version, parsed, navigation));
        eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.documentation_published,
                provider.getName(), versionNumber, parsed.pages().size() + " pages"
                        + (Boolean.TRUE.equals(replaced) ? ", replacing the previous documentation" : ""));
        return new Result(Boolean.TRUE.equals(replaced), parsed.pages().size(), parsed.totalBytes(), parsed.skipped());
    }

    /**
     * Replaces the set under the version lock, checking the version again: the archive was read after the first check,
     * and a concurrent request may have removed or deleted the version since.
     */
    private boolean replace(Provider provider, Version unlocked, Parsed parsed, String navigation) {
        Version version = versionRepository.lockById(unlocked.getId())
                .orElseThrow(() -> versionNotFound(provider, unlocked.getVersionNumber()));
        refuseRemoved(version);
        ProviderDocumentation documentation = version.getDocumentation();
        boolean replaced = documentation != null;
        if (replaced) {
            // Bulk delete and flush before inserting: Hibernate would otherwise insert first and hit the unique key.
            pageRepository.deleteAllOfDocumentation(documentation.getId());
        } else {
            documentation = new ProviderDocumentation();
        }
        documentation.setNavigation(navigation);
        documentation.setPageCount(parsed.pages().size());
        documentation.setTotalBytes(parsed.totalBytes());
        documentation = documentationRepository.saveAndFlush(documentation);
        if (!replaced) {
            version.setDocumentation(documentation);
            versionRepository.save(version);
        }
        List<ProviderDocumentationPage> pages = new ArrayList<>();
        for (Page page : parsed.pages()) {
            ProviderDocumentationPage row = new ProviderDocumentationPage();
            row.setDocumentation(documentation);
            row.setKind(page.kind());
            row.setSlug(page.slug());
            row.setTitle(page.title());
            row.setSubcategory(page.subcategory());
            row.setDescription(page.description());
            row.setContent(page.content());
            pages.add(row);
        }
        pageRepository.saveAll(pages);
        return replaced;
    }

    // --- archive --------------------------------------------------------------------------------------------------

    private Path spool(InputStream body) {
        long limit = archiveLimit();
        Path archive;
        try {
            archive = PrivateTempFiles.create("provider-docs", ".zip");
        } catch (IOException e) {
            throw new ProviderPublishException(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable",
                    "No temporary space for the archive; try again shortly.", null, 5, e);
        }
        try (InputStream in = new SizeLimitedInputStream(body, limit, () -> tooLarge("The archive", limit));
             OutputStream out = Files.newOutputStream(archive)) {
            in.transferTo(out);
            return archive;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException _) {
                // best effort
            }
            if (e instanceof ProviderPublishException publishException) {
                throw publishException;
            }
            throw new ProviderPublishException(HttpStatus.BAD_REQUEST, "incomplete_upload",
                    "The upload of the documentation archive ended before the whole file arrived. Upload it again.",
                    null, null, e);
        }
    }

    Parsed parse(Path archive) {
        Contents contents = new Contents();
        int entries = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> all = zip.entries();
            while (all.hasMoreElements()) {
                ZipEntry entry = all.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                if (++entries > properties.getMaxDocumentationPages()) {
                    throw new ProviderPublishException(HttpStatus.CONTENT_TOO_LARGE, "documentation_too_large",
                            "The archive holds more than " + properties.getMaxDocumentationPages() + " files.", null);
                }
                readEntry(zip, entry, contents);
            }
        } catch (IOException _) {
            throw ProviderPublishException.unprocessable("not_a_zip_archive",
                    "The documentation must be uploaded as a zip archive of the docs directory.", null);
        }
        return new Parsed(contents.pages, contents.totalBytes, contents.skipped);
    }

    /**
     * What {@link #parse} has read so far. Every page file read counts towards the size limit, skipped or not
     * ({@code readBytes}); only the pages kept make up the stored size ({@code totalBytes}).
     */
    private static final class Contents {
        private final List<Page> pages = new ArrayList<>();
        private final List<Skipped> skipped = new ArrayList<>();
        private final Set<String> seen = new HashSet<>();
        private long readBytes;
        private long totalBytes;
    }

    /** Adds one archive file to the contents as a page, or as a skipped file with the reason. */
    private void readEntry(ZipFile zip, ZipEntry entry, Contents contents) throws IOException {
        String name = entry.getName();
        Located located = locate(name);
        if (located == null) {
            contents.skipped.add(new Skipped(name, "Not a documentation page."));
            return;
        }
        Optional<byte[]> bytes = readBounded(zip, entry, properties.getMaxDocumentationPageSizeBytes());
        if (bytes.isEmpty()) {
            contents.skipped.add(new Skipped(name, "Page is larger than the limit of "
                    + ProviderPublishException.humanBytes(properties.getMaxDocumentationPageSizeBytes()) + "."));
            return;
        }
        contents.readBytes += bytes.get().length;
        if (contents.readBytes > properties.getMaxDocumentationSizeBytes()) {
            throw tooLarge("The documentation set", properties.getMaxDocumentationSizeBytes());
        }
        if (!contents.seen.add(located.kind() + "/" + located.slug())) {
            contents.skipped.add(new Skipped(name, "Another file already provides this page."));
            return;
        }
        String text = utf8(bytes.get());
        if (text == null) {
            contents.skipped.add(new Skipped(name, "Not UTF-8 text."));
            return;
        }
        Page page = page(located, text);
        if (page == null) {
            contents.skipped.add(new Skipped(name, "The frontmatter cannot be read."));
            return;
        }
        contents.pages.add(page);
        contents.totalBytes += bytes.get().length;
    }

    record Located(ProviderDocumentationKind kind, String slug) {
    }

    /** Maps an archive path to a page kind and slug, or {@code null} for a file that is not a page. */
    static Located locate(String entryName) {
        String path = entryName.replace('\\', '/');
        if (path.startsWith("/") || path.contains("../") || path.contains("/..")) {
            return null;
        }
        for (String prefix : new String[]{"website/docs/", "docs/"}) {
            if (path.startsWith(prefix)) {
                path = path.substring(prefix.length());
                break;
            }
        }
        String[] parts = path.split("/");
        if (parts.length == 1) {
            String slug = stripExtension(parts[0]);
            return "index".equals(slug) ? new Located(ProviderDocumentationKind.overview, "index") : null;
        }
        if (parts.length != 2) {
            return null;
        }
        ProviderDocumentationKind kind = DIRECTORIES.get(parts[0]);
        String slug = stripExtension(parts[1]);
        if (kind == null || slug == null || !SLUG.matcher(slug).matches()) {
            return null;
        }
        return new Located(kind, slug);
    }

    private static String stripExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String extension : EXTENSIONS) {
            if (lower.endsWith(extension) && fileName.length() > extension.length()) {
                return fileName.substring(0, fileName.length() - extension.length());
            }
        }
        return null;
    }

    /** The entry's bytes, or empty when it is larger than the limit. */
    private static Optional<byte[]> readBounded(ZipFile zip, ZipEntry entry, long limit) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long read = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                read += n;
                if (read > limit) {
                    return Optional.empty();
                }
                out.write(buffer, 0, n);
            }
            return Optional.of(out.toByteArray());
        }
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException _) {
            return null;
        }
    }

    /** Splits off YAML frontmatter ({@code ---} lines) and reads the keys the registry uses. */
    Page page(Located located, String text) {
        String body = text.startsWith("\uFEFF") ? text.substring(1) : text;
        Map<?, ?> frontmatter = Map.of();
        if (body.startsWith("---\n") || body.startsWith("---\r\n")) {
            int start = body.indexOf('\n') + 1;
            int end = closingFence(body, start);
            Optional<Map<?, ?>> read = end < 0 ? Optional.empty() : frontmatter(body.substring(start, end));
            if (read.isEmpty()) {
                return null;
            }
            frontmatter = read.get();
            int after = body.indexOf('\n', end + 1);
            body = after < 0 ? "" : body.substring(after + 1);
        }
        String defaultTitle = located.kind() == ProviderDocumentationKind.overview ? "Overview" : located.slug();
        String title = limit(text(frontmatter.get("page_title")), MAX_TITLE);
        return new Page(located.kind(), located.slug(), title == null || title.isBlank() ? defaultTitle : title,
                limit(text(frontmatter.get("subcategory")), MAX_SUBCATEGORY),
                limit(text(frontmatter.get("description")), MAX_DESCRIPTION), body);
    }

    /** The frontmatter's keys, or empty when the YAML cannot be read or is not a mapping. */
    private Optional<Map<?, ?>> frontmatter(String yaml) {
        try {
            Object loaded = yaml().load(yaml);
            if (loaded == null) {
                return Optional.of(Map.of());
            }
            return loaded instanceof Map<?, ?> map ? Optional.of(map) : Optional.empty();
        } catch (RuntimeException _) {
            return Optional.empty();
        }
    }

    private static int closingFence(String text, int from) {
        int position = from;
        while (position <= text.length()) {
            int lineEnd = text.indexOf('\n', position);
            String line = (lineEnd < 0 ? text.substring(position) : text.substring(position, lineEnd)).stripTrailing();
            if (line.equals("---")) {
                return position;
            }
            if (lineEnd < 0) {
                return -1;
            }
            position = lineEnd + 1;
        }
        return -1;
    }

    private Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(10);
        options.setAllowRecursiveKeys(false);
        options.setNestingDepthLimit(10);
        options.setCodePointLimit((int) Math.min(Integer.MAX_VALUE, properties.getMaxDocumentationPageSizeBytes()));
        return new Yaml(new SafeConstructor(options));
    }

    private static String text(Object value) {
        if (value == null || value instanceof Map<?, ?> || value instanceof List<?>) {
            return null;
        }
        String text = value.toString().strip();
        return text.isEmpty() ? null : text;
    }

    private static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    String navigation(List<Page> pages) {
        List<Map<String, String>> entries = new ArrayList<>();
        pages.stream()
                .sorted(Comparator.comparing(Page::kind)
                        .thenComparing(page -> page.subcategory() == null ? "" : page.subcategory().toLowerCase(Locale.ROOT))
                        .thenComparing(page -> page.title().toLowerCase(Locale.ROOT)))
                .forEach(page -> {
                    Map<String, String> entry = new LinkedHashMap<>();
                    entry.put("kind", page.kind().name());
                    entry.put("slug", page.slug());
                    entry.put("title", page.title());
                    entry.put("subcategory", page.subcategory());
                    entries.add(entry);
                });
        try {
            return objectMapper.writeValueAsString(entries);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ProviderPublishException versionNotFound(Provider provider, String versionNumber) {
        return new ProviderPublishException(HttpStatus.NOT_FOUND, "version_not_found", "Provider " + provider.getName()
                + " has no version " + versionNumber + ". Publish its checksums file first.", null);
    }

    private static void refuseRemoved(Version version) {
        if (version.getStatus() == VersionStatus.removed) {
            throw ProviderPublishException.conflict("version_removed", "Version " + version.getVersionNumber()
                    + " is removed; its documentation is no longer shown.", null);
        }
    }

    private static ProviderPublishException tooLarge(String what, long limit) {
        return new ProviderPublishException(HttpStatus.CONTENT_TOO_LARGE, "documentation_too_large",
                what + " is larger than the limit of " + ProviderPublishException.humanBytes(limit) + " (" + limit
                        + " bytes).", null);
    }
}
