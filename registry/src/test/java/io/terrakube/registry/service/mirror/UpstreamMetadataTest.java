package io.terrakube.registry.service.mirror;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.terrakube.registry.plugin.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UpstreamMetadataTest {

    private WireMockServer upstream;
    private StorageService storage;
    private URI uri;

    @BeforeEach
    void setUp() {
        upstream = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("localhost"));
        upstream.start();
        storage = mock(StorageService.class);
        uri = URI.create("http://localhost:" + upstream.port() + "/v1/modules/acme/net/aws/versions");
    }

    @AfterEach
    void tearDown() {
        upstream.stop();
    }

    private UpstreamMetadata metadata() {
        MirrorProperties properties = new MirrorProperties();
        MirrorDownloadGuard guard = new MirrorDownloadGuard(MirrorDownloadGuardTest.localhostIsPublic(), true, Duration.ofSeconds(5));
        return new UpstreamMetadata(guard, storage, properties);
    }

    @Test
    void freshDocumentIsServedAndStored() {
        upstream.stubFor(get(uri.getPath()).willReturn(aResponse().withBody("{\"fresh\":true}")));
        AtomicReference<String> written = new AtomicReference<>();
        doAnswer(invocation -> {
            written.set(Files.readString(invocation.getArgument(1, Path.class)));
            return null;
        }).when(storage).writeObject(eq(UpstreamMetadata.key(uri)), any(Path.class), eq("application/json"));

        assertThat(metadata().get(uri)).contains("{\"fresh\":true}");
        assertThat(written.get()).isEqualTo("{\"fresh\":true}");
        assertThat(UpstreamMetadata.key(uri)).startsWith("mirror-metadata/localhost/");
    }

    @Test
    void upstreamFailureServesTheStoredCopy() {
        upstream.stubFor(get(uri.getPath()).willReturn(aResponse().withStatus(503)));
        when(storage.readObject(UpstreamMetadata.key(uri)))
                .thenReturn(Optional.of(new ByteArrayInputStream("{\"stored\":true}".getBytes(StandardCharsets.UTF_8))));

        UpstreamMetadata metadata = metadata();
        assertThat(metadata.get(uri)).contains("{\"stored\":true}");
        // Kept in memory: the second request does not go upstream again.
        assertThat(metadata.get(uri)).contains("{\"stored\":true}");
        assertThat(upstream.getAllServeEvents()).hasSize(1);
        verify(storage, never()).writeObject(anyString(), any(Path.class), anyString());
    }

    @Test
    void upstreamFailureWithoutAStoredCopyFails() {
        upstream.stubFor(get(uri.getPath()).willReturn(aResponse().withStatus(502)));
        when(storage.readObject(anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> metadata().get(uri)).isInstanceOf(MirrorUpstreamException.class);
    }

    @Test
    void notFoundIsAnAnswerAndNeverFallsBack() {
        upstream.stubFor(get(uri.getPath()).willReturn(aResponse().withStatus(404)));

        assertThat(metadata().get(uri)).isEmpty();
        verify(storage, never()).readObject(anyString());
    }

    @Test
    void storageFailureDoesNotFailAFreshAnswer() {
        upstream.stubFor(get(uri.getPath()).willReturn(aResponse().withBody("{}")));
        doThrow(new IllegalStateException("bucket down")).when(storage).writeObject(anyString(), any(Path.class), anyString());

        assertThat(metadata().get(uri)).contains("{}");
    }
}
