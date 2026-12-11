package io.terrakube.api.plugin.storage.azure;

import com.azure.core.http.rest.PagedIterable;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.ListBlobsOptions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AzureRegistryObjectsTest {

    private static final String KEY = "providers/o/p/v/terraform-provider-x_1.0.0_linux_amd64.zip";

    @Mock
    BlobServiceClient blobServiceClient;

    @Mock
    BlobContainerClient containerClient;

    @Mock
    BlobClient blobClient;

    @TempDir
    Path tempDir;

    AzureStorageTypeServiceImpl service;

    @BeforeEach
    void setUp() {
        service = AzureStorageTypeServiceImpl.builder().blobServiceClient(blobServiceClient)
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry())).build();
        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
    }

    @Test
    void writesIntoTheRegistryContainerWithTheContentType() throws Exception {
        Path file = Files.writeString(tempDir.resolve("f.zip"), "zip");
        when(containerClient.getBlobClient(KEY)).thenReturn(blobClient);

        service.writeRegistryObject(KEY, file, "application/zip");

        verify(containerClient).createIfNotExists();
        verify(blobClient).uploadFromFile(file.toString(), true);
        ArgumentCaptor<BlobHttpHeaders> headers = ArgumentCaptor.forClass(BlobHttpHeaders.class);
        verify(blobClient).setHttpHeaders(headers.capture());
        assertThat(headers.getValue().getContentType()).isEqualTo("application/zip");
    }

    @Test
    void existsAsksTheBlob() {
        when(containerClient.getBlobClient(KEY)).thenReturn(blobClient);
        when(blobClient.exists()).thenReturn(true, false);
        assertThat(service.registryObjectExists(KEY)).isTrue();
        assertThat(service.registryObjectExists(KEY)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deletesEveryBlobUnderThePrefix() {
        when(containerClient.exists()).thenReturn(true);
        BlobItem item = new BlobItem().setName("providers/o/p/v/a");
        PagedIterable<BlobItem> page = mock(PagedIterable.class);
        when(page.iterator()).thenReturn(List.of(item).iterator());
        when(containerClient.listBlobs(any(ListBlobsOptions.class), isNull())).thenReturn(page);
        when(containerClient.getBlobClient("providers/o/p/v/a")).thenReturn(blobClient);

        service.deleteRegistryObjects("providers/o/p/v/");

        ArgumentCaptor<ListBlobsOptions> options = ArgumentCaptor.forClass(ListBlobsOptions.class);
        verify(containerClient).listBlobs(options.capture(), isNull());
        assertThat(options.getValue().getPrefix()).isEqualTo("providers/o/p/v/");
        verify(blobClient).delete();
    }
}
