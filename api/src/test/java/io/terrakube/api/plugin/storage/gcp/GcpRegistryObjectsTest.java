package io.terrakube.api.plugin.storage.gcp;

import com.google.api.gax.paging.Page;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GcpRegistryObjectsTest {

    private static final String KEY = "providers/o/p/v/terraform-provider-x_1.0.0_linux_amd64.zip";

    @Mock
    Storage storage;

    @TempDir
    Path tempDir;

    GcpStorageTypeServiceImpl service;

    @BeforeEach
    void setUp() {
        service = GcpStorageTypeServiceImpl.builder().storage(storage).bucketName("bucket")
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry())).build();
    }

    @Test
    void writesAtTheBucketRootWithTheContentType() throws Exception {
        Path file = Files.writeString(tempDir.resolve("f.zip"), "zip");

        service.writeRegistryObject(KEY, file, "application/zip");

        ArgumentCaptor<BlobInfo> info = ArgumentCaptor.forClass(BlobInfo.class);
        verify(storage).createFrom(info.capture(), eq(file));
        assertThat(info.getValue().getBlobId()).isEqualTo(BlobId.of("bucket", KEY));
        assertThat(info.getValue().getContentType()).isEqualTo("application/zip");
    }

    @Test
    void existsWhenTheBlobIsFound() {
        Blob blob = mock(Blob.class);
        when(storage.get(BlobId.of("bucket", KEY))).thenReturn(blob).thenReturn(null);
        assertThat(service.registryObjectExists(KEY)).isTrue();
        assertThat(service.registryObjectExists(KEY)).isFalse();
    }

    @Test
    void existsThrowsWhenStorageCannotAnswer() {
        when(storage.get(any(BlobId.class))).thenThrow(new RuntimeException("unavailable"));
        assertThatThrownBy(() -> service.registryObjectExists(KEY)).isInstanceOf(StorageUnavailableException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deletesEveryBlobUnderThePrefix() {
        Blob blob = mock(Blob.class);
        when(blob.getBlobId()).thenReturn(BlobId.of("bucket", "providers/o/p/v/a"));
        when(blob.getName()).thenReturn("providers/o/p/v/a");
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(List.of(blob));
        when(storage.list(eq("bucket"), any(Storage.BlobListOption.class))).thenReturn(page);

        service.deleteRegistryObjects("providers/o/p/v/");

        verify(storage).delete(BlobId.of("bucket", "providers/o/p/v/a"));
    }
}
