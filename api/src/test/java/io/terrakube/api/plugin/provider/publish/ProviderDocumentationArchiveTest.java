package io.terrakube.api.plugin.provider.publish;

import io.terrakube.api.rs.provider.documentation.ProviderDocumentationKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProviderDocumentationArchiveTest {

    @TempDir
    Path dir;

    private final ProviderPublishProperties properties = new ProviderPublishProperties();

    private ProviderDocumentationService service() {
        return new ProviderDocumentationService(null, null, null, null, properties, mock(PlatformTransactionManager.class),
                new com.fasterxml.jackson.databind.ObjectMapper());
    }

    private Path zip(Map<String, byte[]> entries) throws IOException {
        Path file = Files.createTempFile(dir, "docs", ".zip");
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(Deflater.BEST_COMPRESSION);
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                if (entry.getValue() != null) {
                    zip.write(entry.getValue());
                }
                zip.closeEntry();
            }
        }
        return file;
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, byte[]> standard() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("index.md", text("---\npage_title: \"internal Provider\"\ndescription: |-\n  Talks to internal APIs.\n---\n# internal\n"));
        entries.put("resources/", null);
        entries.put("resources/widget.md", text("---\npage_title: \"internal_widget Resource - internal\"\nsubcategory: \"Widgets\"\n---\n# internal_widget\n"));
        entries.put("data-sources/widget.md", text("# no frontmatter\n"));
        entries.put("ephemeral-resources/token.md", text("# token\n"));
        entries.put("list-resources/widgets.md", text("# widgets\n"));
        entries.put("actions/restart.md", text("# restart\n"));
        entries.put("functions/parse.md", text("# parse\n"));
        entries.put("guides/getting-started.md", text("---\npage_title: Getting started\n---\nHello\n"));
        return entries;
    }

    @Test
    void standardLayoutMapsToKindsAndFrontmatterIsRemoved() throws IOException {
        ProviderDocumentationService.Parsed parsed = service().parse(zip(standard()));

        assertThat(parsed.skipped()).isEmpty();
        assertThat(parsed.pages()).extracting(ProviderDocumentationService.Page::kind).containsExactlyInAnyOrder(
                ProviderDocumentationKind.overview, ProviderDocumentationKind.resource, ProviderDocumentationKind.data_source,
                ProviderDocumentationKind.ephemeral_resource, ProviderDocumentationKind.list_resource,
                ProviderDocumentationKind.action, ProviderDocumentationKind.function, ProviderDocumentationKind.guide);
        ProviderDocumentationService.Page overview = parsed.pages().stream()
                .filter(page -> page.kind() == ProviderDocumentationKind.overview).findFirst().orElseThrow();
        assertThat(overview.slug()).isEqualTo("index");
        assertThat(overview.title()).isEqualTo("internal Provider");
        assertThat(overview.description()).isEqualTo("Talks to internal APIs.");
        assertThat(overview.content()).isEqualTo("# internal\n");
        ProviderDocumentationService.Page widget = parsed.pages().stream()
                .filter(page -> page.kind() == ProviderDocumentationKind.resource).findFirst().orElseThrow();
        assertThat(widget.slug()).isEqualTo("widget");
        assertThat(widget.subcategory()).isEqualTo("Widgets");
        assertThat(parsed.pages()).filteredOn(page -> page.kind() == ProviderDocumentationKind.data_source)
                .singleElement().satisfies(page -> {
                    assertThat(page.title()).isEqualTo("widget");
                    assertThat(page.content()).isEqualTo("# no frontmatter\n");
                });
    }

    @Test
    void leadingDocsDirectoryAndLegacyLayoutAreAccepted() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("docs/index.html.markdown", text("# index\n"));
        entries.put("docs/r/thing.html.markdown", text("---\nlayout: \"internal\"\npage_title: \"thing\"\nsidebar_current: \"x\"\n---\nbody\n"));
        entries.put("docs/d/thing.html.md", text("body\n"));
        entries.put("website/docs/guides/start.markdown", text("body\n"));
        ProviderDocumentationService.Parsed parsed = service().parse(zip(entries));
        assertThat(parsed.skipped()).isEmpty();
        assertThat(parsed.pages()).extracting(page -> page.kind() + "/" + page.slug())
                .containsExactlyInAnyOrder("overview/index", "resource/thing", "data_source/thing", "guide/start");
    }

    @Test
    void otherFilesAndBadPagesAreSkippedWithAReason() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>(standard());
        entries.put("images/diagram.png", new byte[]{1, 2, 3});
        entries.put("README.md", text("# readme\n"));
        entries.put("resources/nested/deep.md", text("x"));
        entries.put("resources/big.md", new byte[(int) properties.getMaxDocumentationPageSizeBytes() + 1]);
        entries.put("resources/latin1.md", new byte[]{(byte) 0xE9, (byte) 0xFF});
        entries.put("resources/broken.md", text("---\npage_title: [unclosed\n---\nbody\n"));
        entries.put("resources/unterminated.md", text("---\npage_title: x\nbody without fence\n"));
        entries.put("resources/evil.md", text("---\npage_title: !!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL [\"http://e\"]]]]\n---\nx\n"));
        entries.put("resources/bomb.md", text("---\na: &a [x,x,x,x,x,x,x,x,x]\nb: &b [*a,*a,*a,*a,*a,*a,*a,*a,*a]\nc: &c [*b,*b,*b,*b,*b,*b,*b,*b,*b]\nd: [*c,*c,*c,*c,*c,*c,*c,*c,*c]\n---\nx\n"));
        entries.put("r/widget.html.markdown", text("duplicate of resources/widget.md"));

        ProviderDocumentationService.Parsed parsed = service().parse(zip(entries));

        assertThat(parsed.pages()).hasSize(8);
        assertThat(parsed.skipped()).extracting(ProviderDocumentationService.Skipped::file).containsExactlyInAnyOrder(
                "images/diagram.png", "README.md", "resources/nested/deep.md", "resources/big.md",
                "resources/latin1.md", "resources/broken.md", "resources/unterminated.md", "resources/evil.md",
                "resources/bomb.md", "r/widget.html.markdown");
        assertThat(parsed.skipped()).filteredOn(skip -> skip.file().equals("resources/big.md"))
                .singleElement().extracting(ProviderDocumentationService.Skipped::reason).asString().contains("1 MiB");
    }

    @Test
    void highlyCompressedEntryIsCutOffAtThePageLimit() throws IOException {
        properties.setMaxDocumentationPageSizeBytes(64 * 1024);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("index.md", text("# ok\n"));
        entries.put("resources/zeros.md", new byte[50 * 1024 * 1024]);
        Path archive = zip(entries);
        assertThat(Files.size(archive)).isLessThan(200 * 1024);

        ProviderDocumentationService.Parsed parsed = service().parse(archive);
        assertThat(parsed.pages()).hasSize(1);
        assertThat(parsed.totalBytes()).isLessThan(64 * 1024);
    }

    @Test
    void storedSizeCountsOnlyThePagesKeptButSkippedPagesCountTowardsTheLimit() throws IOException {
        byte[] index = text("# ok\n");
        byte[] widget = text("# widget\n");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("index.md", index);
        entries.put("resources/widget.md", widget);
        entries.put("r/widget.md", text("# the same page again, from the legacy directory\n"));
        entries.put("resources/latin1.md", new byte[]{(byte) 0xE9, (byte) 0xFF});
        entries.put("resources/broken.md", text("---\npage_title: [unclosed\n---\nbody\n"));

        ProviderDocumentationService.Parsed parsed = service().parse(zip(entries));
        assertThat(parsed.pages()).hasSize(2);
        assertThat(parsed.skipped()).hasSize(3);
        assertThat(parsed.totalBytes()).isEqualTo(index.length + widget.length);

        properties.setMaxDocumentationSizeBytes(1000);
        Map<String, byte[]> overLimit = new LinkedHashMap<>();
        overLimit.put("resources/a.md", new byte[600]);
        byte[] notUtf8 = new byte[600];
        notUtf8[0] = (byte) 0xFF;
        overLimit.put("resources/b.md", notUtf8);
        Path archive = zip(overLimit);
        ProviderDocumentationService service = service();
        assertThatThrownBy(() -> service.parse(archive))
                .isInstanceOf(ProviderPublishException.class)
                .extracting("code").isEqualTo("documentation_too_large");
    }

    @Test
    void setOverTheTotalOrEntryLimitIsRefused() throws IOException {
        ProviderDocumentationService service = service();
        properties.setMaxDocumentationSizeBytes(1000);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("resources/a.md", new byte[600]);
        entries.put("resources/b.md", new byte[600]);
        Path tooBig = zip(entries);
        assertThatThrownBy(() -> service.parse(tooBig))
                .isInstanceOf(ProviderPublishException.class)
                .extracting("code").isEqualTo("documentation_too_large");

        properties.setMaxDocumentationSizeBytes(20L * 1024 * 1024);
        properties.setMaxDocumentationPages(3);
        Path tooMany = zip(standard());
        assertThatThrownBy(() -> service.parse(tooMany))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("more than 3 files")
                .extracting("code").isEqualTo("documentation_too_large");
    }

    @Test
    void fileThatIsNotAZipIsRefused() throws IOException {
        Path file = Files.writeString(dir.resolve("docs.zip"), "not a zip");
        ProviderDocumentationService service = service();
        assertThatThrownBy(() -> service.parse(file))
                .isInstanceOf(ProviderPublishException.class)
                .extracting("code").isEqualTo("not_a_zip_archive");
    }

    @Test
    void navigationIsSortedByKindSubcategoryAndTitle() {
        String navigation = service().navigation(java.util.List.of(
                new ProviderDocumentationService.Page(ProviderDocumentationKind.guide, "start", "Start", null, null, ""),
                new ProviderDocumentationService.Page(ProviderDocumentationKind.resource, "b", "b", "Widgets", null, ""),
                new ProviderDocumentationService.Page(ProviderDocumentationKind.resource, "a", "a", null, null, ""),
                new ProviderDocumentationService.Page(ProviderDocumentationKind.overview, "index", "Overview", null, null, "")));
        assertThat(navigation).isEqualTo("[{\"kind\":\"overview\",\"slug\":\"index\",\"title\":\"Overview\",\"subcategory\":null},"
                + "{\"kind\":\"resource\",\"slug\":\"a\",\"title\":\"a\",\"subcategory\":null},"
                + "{\"kind\":\"resource\",\"slug\":\"b\",\"title\":\"b\",\"subcategory\":\"Widgets\"},"
                + "{\"kind\":\"guide\",\"slug\":\"start\",\"title\":\"Start\",\"subcategory\":null}]");
    }
}
