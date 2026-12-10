package io.terrakube.registry.service.mirror;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.terrakube.registry.plugin.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModuleMirrorServiceTest {

    private static final String BASE = "module-mirror/localhost/cloudposse/label/null/0.25.0";

    private WireMockServer upstream;
    private StorageService storage;
    private MirrorProperties properties;
    /** What the mocked storage holds, by key. */
    private final Map<String, byte[]> stored = new HashMap<>();

    @BeforeEach
    void setUp() {
        upstream = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("localhost"));
        upstream.start();
        storage = mock(StorageService.class);
        doAnswer(invocation -> {
            stored.put(invocation.getArgument(0), Files.readAllBytes(invocation.getArgument(1, Path.class)));
            return null;
        }).when(storage).writeObject(anyString(), any(Path.class), anyString());
        when(storage.readObject(anyString())).thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.<String>getArgument(0)))
                .map(ByteArrayInputStream::new));
        properties = new MirrorProperties();
        properties.setModulesEnabled(true);
        properties.setAllowInsecureUpstreams(true);
        properties.setUpstreams(List.of(URI.create("http://localhost:" + upstream.port())));

        upstream.stubFor(get("/.well-known/terraform.json").willReturn(aResponse().withBody("{\"modules.v1\":\"/v1/modules/\"}")));
        upstream.stubFor(get("/v1/modules/cloudposse/label/null/versions").willReturn(aResponse().withBody("""
                {"modules":[{"versions":[{"version":"0.25.0"},{"version":"0.24.1"},{"version":"bad/../version"}]}]}""")));
    }

    @AfterEach
    void tearDown() {
        upstream.stop();
    }

    private ModuleMirrorService service() {
        MirrorDownloadGuard guard = new MirrorDownloadGuard(MirrorDownloadGuardTest.localhostIsPublic(), true, Duration.ofSeconds(10));
        ModuleMirrorService service = new ModuleMirrorService(storage, guard, properties, new UpstreamMetadata(guard, storage, properties));
        service.fetcher.github = URI.create("http://localhost:" + upstream.port() + "/gh/");
        return service;
    }

    private static byte[] zip(String... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (String entry : entries) {
                out.putNextEntry(new ZipEntry(entry));
                if (!entry.endsWith("/")) {
                    out.write(("content of " + entry).getBytes(StandardCharsets.UTF_8));
                }
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static List<String> entries(byte[] zip) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    private void stubDownload(String location) {
        upstream.stubFor(get("/v1/modules/cloudposse/label/null/0.25.0/download")
                .willReturn(aResponse().withStatus(204).withHeader("X-Terraform-Get", location)));
    }

    @Test
    void versionsComeFromTheUpstreamAndInvalidOnesAreDropped() {
        assertThat(service().versions("localhost", "cloudposse", "label", "null")).contains(List.of("0.25.0", "0.24.1"));
    }

    @Test
    void notAnUpstreamOrDisabledIsEmpty() {
        assertThat(service().versions("registry.example.com", "cloudposse", "label", "null")).isEmpty();
        properties.setModulesEnabled(false);
        assertThat(service().versions("localhost", "cloudposse", "label", "null")).isEmpty();
        assertThat(service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0")).isEmpty();
    }

    @Test
    void firstDownloadFetchesRepacksAndStoresThenNeverGoesUpstreamAgain() throws IOException {
        stubDownload("git::https://github.com/cloudposse/terraform-null-label?ref=488ab91e");
        upstream.stubFor(get("/gh/cloudposse/terraform-null-label/archive/488ab91e.zip").willReturn(aResponse()
                .withBody(zip("terraform-null-label-488ab91e/", "terraform-null-label-488ab91e/main.tf",
                        "terraform-null-label-488ab91e/exports/context.tf"))));

        ModuleMirrorService service = service();
        assertThat(service.ensureStored("localhost", "cloudposse", "label", "null", "0.25.0")).contains("");
        assertThat(entries(stored.get(BASE + ".zip"))).containsExactly("main.tf", "exports/context.tf");
        assertThat(new String(stored.get(BASE + ".json"), StandardCharsets.UTF_8)).contains("\"subdir\":\"\"");
        assertThat(service.archiveKey("localhost", "cloudposse", "label", "null", "0.25.0")).isEqualTo(BASE + ".zip");

        upstream.resetAll();
        assertThat(service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0")).contains("");
        assertThat(upstream.getAllServeEvents()).isEmpty();
    }

    @Test
    void subdirectoryIsKeptForTheDownloadUrl() throws IOException {
        stubDownload("git::https://github.com/cloudposse/terraform-null-label.git//modules/x?ref=v1");
        upstream.stubFor(get("/gh/cloudposse/terraform-null-label/archive/v1.zip").willReturn(aResponse()
                .withBody(zip("repo-v1/modules/x/main.tf", "repo-v1/README.md"))));

        assertThat(service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0")).contains("modules/x");
        upstream.verify(getRequestedFor(urlEqualTo("/gh/cloudposse/terraform-null-label/archive/v1.zip")));
    }

    @Test
    void missingSubdirectoryStoresNothing() throws IOException {
        stubDownload("git::https://github.com/cloudposse/terraform-null-label//nope?ref=v1");
        upstream.stubFor(get("/gh/cloudposse/terraform-null-label/archive/v1.zip").willReturn(aResponse()
                .withBody(zip("repo-v1/main.tf"))));

        assertThatThrownBy(() -> service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0"))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("not in the archive");
        assertThat(stored).doesNotContainKey(BASE + ".json");
    }

    @Test
    void archiveEntriesOutsideTheRootAreRefused() throws IOException {
        stubDownload("git::https://github.com/cloudposse/terraform-null-label?ref=v1");
        upstream.stubFor(get("/gh/cloudposse/terraform-null-label/archive/v1.zip").willReturn(aResponse()
                .withBody(zip("repo-v1/main.tf", "repo-v1/../../evil.tf"))));

        assertThatThrownBy(() -> service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0"))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("escapes");
        assertThat(stored).doesNotContainKey(BASE + ".json");
    }

    @Test
    void openTofuStyleJsonLocationIsUnderstood() throws IOException {
        upstream.stubFor(get("/v1/modules/cloudposse/label/null/0.25.0/download").willReturn(aResponse()
                .withBody("{\"location\":\"git::https://github.com/cloudposse/terraform-null-label?ref=v1\"}")));
        upstream.stubFor(get("/gh/cloudposse/terraform-null-label/archive/v1.zip").willReturn(aResponse()
                .withBody(zip("repo-v1/main.tf"))));

        assertThat(service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0")).contains("");
    }

    @Test
    void unknownVersionIsEmpty() {
        upstream.stubFor(get("/v1/modules/cloudposse/label/null/9.9.9/download").willReturn(aResponse().withStatus(404)));

        assertThat(service().ensureStored("localhost", "cloudposse", "label", "null", "9.9.9")).isEmpty();
    }

    @Test
    void upstreamOutageWithNothingStoredIsAnUpstreamError() {
        upstream.stubFor(get("/v1/modules/cloudposse/label/null/0.25.0/download").willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> service().ensureStored("localhost", "cloudposse", "label", "null", "0.25.0"))
                .isInstanceOf(MirrorUpstreamException.class);
    }

    @Test
    void versionsSurviveAnUpstreamOutageOnceSeen() {
        assertThat(service().versions("localhost", "cloudposse", "label", "null")).contains(List.of("0.25.0", "0.24.1"));
        upstream.resetAll();
        upstream.stubFor(get(com.github.tomakehurst.wiremock.client.WireMock.anyUrl()).willReturn(aResponse().withStatus(503)));

        // A new service has an empty memory cache, like another replica or a restart.
        assertThat(service().versions("localhost", "cloudposse", "label", "null")).contains(List.of("0.25.0", "0.24.1"));
    }
}
