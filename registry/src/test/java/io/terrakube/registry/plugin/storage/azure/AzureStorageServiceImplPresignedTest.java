package io.terrakube.registry.plugin.storage.azure;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.UserDelegationKey;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.git.GitService;
import io.terrakube.registry.service.git.ModuleVersionDownload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.mockito.ArgumentCaptor;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AzureStorageServiceImplPresignedTest {

    @TempDir
    Path tempDir;

    // ---- Helper: build a service with presigned redirect enabled ----
    private AzureStorageServiceImpl buildServiceWithRedirect(BlobServiceClient blobServiceClient,
            GitService gitService, boolean redirectEnabled) {
        return AzureStorageServiceImpl.builder()
                .blobServiceClient(blobServiceClient)
                .gitService(gitService)
                .registryHostname("https://registry.terrakube.io")
                .presignedRedirectEnabled(redirectEnabled)
                .presignedUrlExpirySeconds(300)
                .build();
    }

    // ---- getPresignedDownloadUrl: flag OFF ----

    @Test
    void getPresignedDownloadUrl_whenDisabled_returnsEmpty() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        GitService gitService = mock(GitService.class);

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);
        Optional<URI> result = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");

        assertTrue(result.isEmpty(), "Expected Optional.empty() when presignedRedirectEnabled=false");
        verifyNoInteractions(blobServiceClient);
    }

    // ---- getPresignedDownloadUrl: flag ON, SAS token generated ----

    @Test
    void getPresignedDownloadUrl_whenEnabled_returnsSasUri() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl())
                .thenReturn("https://myaccount.blob.core.windows.net/registry/org/module/azure/1.0.0/module.zip");
        when(blobClient.generateSas(any())).thenReturn(
                "sv=2021-06-08&se=2099-01-01T00%3A00%3A00Z&sr=b&sp=r&sig=REDACTED");

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, true);
        Optional<URI> result = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");

        assertTrue(result.isPresent(), "Expected a URI when presignedRedirectEnabled=true");
        String uriStr = result.get().toString();
        assertTrue(uriStr.startsWith("https://myaccount.blob.core.windows.net/registry/"),
                "SAS URL should point to Azure Blob");
        assertTrue(uriStr.contains("sig="), "SAS URL should include signature parameter");
    }

    @Test
    void getPresignedDownloadUrl_pathEndsInZipWithoutDoubleSlash() {
        BlobServiceClient realClient = new com.azure.storage.blob.BlobServiceClientBuilder()
                .connectionString("DefaultEndpointsProtocol=https;AccountName=myaccount;"
                        + "AccountKey=" + java.util.Base64.getEncoder().encodeToString("secret".getBytes())
                        + ";EndpointSuffix=core.windows.net")
                .buildClient();

        URI uri = buildServiceWithRedirect(realClient, mock(GitService.class), true)
                .getPresignedDownloadUrl("org", "module", "azure", "1.0.0").orElseThrow();

        assertEquals("https", uri.getScheme());
        // The Azure SDK percent-encodes the slashes inside the blob name; Azure and go-getter decode them.
        assertTrue(uri.getPath().endsWith("/module.zip"), uri.getPath());
        assertFalse(uri.getRawPath().contains("//"), uri.getRawPath());
        assertFalse(uri.getPath().contains("//"), uri.getPath());
    }

    // ---- getPresignedDownloadUrl: SAS generation fails → StorageUnavailableException ----

    @Test
    void getPresignedDownloadUrl_whenSasGenerationFails_throwsStorageUnavailable() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl())
                .thenReturn("https://myaccount.blob.core.windows.net/registry/org/module/azure/1.0.0/module.zip");
        when(blobClient.generateSas(any())).thenThrow(new RuntimeException("SAS signing failure"));

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, true);

        assertThrows(StorageUnavailableException.class,
                () -> service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0"));
    }

    // ---- downloadModule: success ----

    @Test
    void downloadModule_returnsBytes() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        byte[] expected = "zip-content".getBytes();
        com.azure.core.util.BinaryData binaryData = com.azure.core.util.BinaryData.fromBytes(expected);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.downloadContent()).thenReturn(binaryData);

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);
        byte[] result = service.downloadModule("org", "module", "azure", "1.0.0");

        assertArrayEquals(expected, result);
    }

    // ---- downloadModule: Azure SDK error → StorageUnavailableException ----

    @Test
    void downloadModule_whenBlobStorageExceptionThrown_throwsStorageUnavailable() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.downloadContent()).thenThrow(
                mock(BlobStorageException.class));

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);

        assertThrows(StorageUnavailableException.class,
                () -> service.downloadModule("org", "module", "azure", "1.0.0"));
    }

    // ---- searchModule: blob already exists, no upload ----

    @Test
    void searchModule_whenBlobExists_skipsUpload() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.exists()).thenReturn(true);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.exists()).thenReturn(true);

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);
        ModuleVersionDownload download = new ModuleVersionDownload("source", "1.0.0", "v1.0.0", "vcsType",
                "vcsConn", "token", "tag", "folder");
        String result = service.searchModule("org", "module", "azure", download);

        assertEquals(
                "https://registry.terrakube.io/terraform/modules/v1/download/org/module/azure/1.0.0/module.zip",
                result);
        verify(blobClient, never()).uploadFromFile(anyString());
        verifyNoInteractions(gitService);
    }

    // ---- searchModule: blob does NOT exist, uploads ----

    @Test
    void searchModule_whenBlobNotExists_uploadsAndReturnsPath() throws IOException {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.exists()).thenReturn(true);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.exists()).thenReturn(false);

        File moduleZip = tempDir.resolve("module.zip").toFile();
        java.nio.file.Files.writeString(moduleZip.toPath(), "zip");
        doAnswer(invocation -> {
            invocation.<GitService.ModuleZipHandler>getArgument(1).accept(moduleZip);
            return null;
        }).when(gitService).withModuleZip(any(ModuleVersionDownload.class), any());

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);
        ModuleVersionDownload download = new ModuleVersionDownload("source", "1.0.0", "v1.0.0", "vcsType",
                "vcsConn", "token", "tag", "folder");
        String result = service.searchModule("org", "module", "azure", download);

        assertEquals(
                "https://registry.terrakube.io/terraform/modules/v1/download/org/module/azure/1.0.0/module.zip",
                result);
        verify(blobClient).uploadFromFile(anyString());
    }

    // ---- searchModule: Azure SDK error → StorageUnavailableException ----

    @Test
    void searchModule_whenBlobStorageExceptionThrown_throwsStorageUnavailable() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        GitService gitService = mock(GitService.class);

        BlobStorageException blobStorageException = mock(BlobStorageException.class);
        when(blobServiceClient.getBlobContainerClient("registry")).thenThrow(blobStorageException);

        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, false);
        ModuleVersionDownload download = new ModuleVersionDownload("source", "1.0.0", "v1.0.0", "vcsType",
                "vcsConn", "token", "tag", "folder");

        assertThrows(StorageUnavailableException.class,
                () -> service.searchModule("org", "module", "azure", download));
        verifyNoInteractions(gitService);
    }

    // ---- Clock skew tolerance: startTime must be set ~1 minute before expiryTime ----

    @Test
    void getPresignedDownloadUrl_sasStartTimeIsOneMinuteBeforeExpiry() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        GitService gitService = mock(GitService.class);

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl())
                .thenReturn("https://myaccount.blob.core.windows.net/registry/org/module/azure/1.0.0/module.zip");

        // Capture the BlobServiceSasSignatureValues passed to generateSas so we can assert
        // that the clock skew startTime grace window is set correctly.
        ArgumentCaptor<BlobServiceSasSignatureValues> sasCaptor =
                ArgumentCaptor.forClass(BlobServiceSasSignatureValues.class);
        when(blobClient.generateSas(sasCaptor.capture())).thenReturn("sv=2021-06-08&sig=REDACTED");

        OffsetDateTime before = OffsetDateTime.now();
        AzureStorageServiceImpl service = buildServiceWithRedirect(blobServiceClient, gitService, true);
        service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
        OffsetDateTime after = OffsetDateTime.now();

        BlobServiceSasSignatureValues captured = sasCaptor.getValue();

        // startTime must be set (non-null) for clock skew protection.
        assertNotNull(captured.getStartTime(),
                "SAS startTime must be set to provide clock skew tolerance");

        // startTime should be at most 1 minute before the test start (i.e. in the past).
        assertTrue(captured.getStartTime().isBefore(before) || captured.getStartTime().isEqual(before),
                "SAS startTime must be at or before the call time to tolerate clients ahead of the server clock");

        // expiryTime should be at least (before + expirySeconds - 1s) to allow a 1-second
        // execution margin without being flaky.
        assertTrue(captured.getExpiryTime().isAfter(before.plusSeconds(299)),
                "SAS expiryTime must reflect the configured presignedUrlExpirySeconds (300s)");

        // The clock skew window: startTime must be at least 59 seconds before expiryTime,
        // which means the full effective validity is expirySeconds + ~60s.
        assertTrue(captured.getExpiryTime().minusSeconds(59).isAfter(captured.getStartTime()),
                "SAS expiryTime should be at least 59 seconds after startTime (60s skew window)");
    }

    // ---- getPresignedDownloadUrl: Microsoft Entra ID client, user delegation SAS ----

    @Test
    void getPresignedDownloadUrl_withEntraId_signsWithACachedUserDelegationKey() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        UserDelegationKey key = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusHours(1));

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl())
                .thenReturn("https://myaccount.blob.core.windows.net/registry/org/module/azure/1.0.0/module.zip");
        when(blobServiceClient.getUserDelegationKey(any(), any())).thenReturn(key);
        when(blobClient.generateUserDelegationSas(any(), same(key))).thenReturn("sv=2021-06-08&skoid=oid&sig=REDACTED");

        AzureStorageServiceImpl service = AzureStorageServiceImpl.builder()
                .blobServiceClient(blobServiceClient)
                .gitService(mock(GitService.class))
                .registryHostname("https://registry.terrakube.io")
                .presignedRedirectEnabled(true)
                .presignedUrlExpirySeconds(300)
                .userDelegationSas(true)
                .build();

        Optional<URI> first = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
        Optional<URI> second = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");

        assertEquals("https://myaccount.blob.core.windows.net/registry/org/module/azure/1.0.0/module.zip"
                + "?sv=2021-06-08&skoid=oid&sig=REDACTED", first.orElseThrow().toString());
        assertEquals(first, second);
        ArgumentCaptor<OffsetDateTime> keyExpiry = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(blobServiceClient, times(1)).getUserDelegationKey(any(), keyExpiry.capture());
        assertTrue(keyExpiry.getValue().isAfter(OffsetDateTime.now().plusSeconds(300)),
                "The user delegation key must outlive the SAS signed with it");
        verify(blobClient, never()).generateSas(any());
    }

    @Test
    void getPresignedDownloadUrl_withEntraId_renewsAUserDelegationKeyThatEndsBeforeTheSas() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        UserDelegationKey expiring = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusMinutes(1));
        UserDelegationKey renewed = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusHours(1));

        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl()).thenReturn("https://myaccount.blob.core.windows.net/registry/module.zip");
        when(blobServiceClient.getUserDelegationKey(any(), any())).thenReturn(expiring, renewed);
        when(blobClient.generateUserDelegationSas(any(), any())).thenReturn("sig=REDACTED");

        AzureStorageServiceImpl service = AzureStorageServiceImpl.builder()
                .blobServiceClient(blobServiceClient)
                .gitService(mock(GitService.class))
                .registryHostname("https://registry.terrakube.io")
                .presignedRedirectEnabled(true)
                .presignedUrlExpirySeconds(300)
                .userDelegationSas(true)
                .build();

        service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
        service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");

        verify(blobServiceClient, times(2)).getUserDelegationKey(any(), any());
        verify(blobClient).generateUserDelegationSas(any(), same(expiring));
        verify(blobClient).generateUserDelegationSas(any(), same(renewed));
    }

    @Test
    void getPresignedDownloadUrl_withEntraId_keepsSigningWithTheCurrentKeyWhileOneRequestRenewsIt() throws Exception {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobClient blobClient = mockRegistryBlob(blobServiceClient);
        // Still covers a 300 s SAS, but ends within the renewal window, so the next request renews it.
        UserDelegationKey current = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusMinutes(8));
        UserDelegationKey renewed = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusHours(1));
        CountDownLatch renewalStarted = new CountDownLatch(1);
        CountDownLatch finishRenewal = new CountDownLatch(1);
        when(blobServiceClient.getUserDelegationKey(any(), any()))
                .thenReturn(current)
                .thenAnswer(invocation -> {
                    renewalStarted.countDown();
                    assertTrue(finishRenewal.await(10, TimeUnit.SECONDS), "The renewal was never released");
                    return renewed;
                });
        AzureStorageServiceImpl service = buildEntraIdService(blobServiceClient);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
            Future<Optional<URI>> renewing = executor.submit(
                    () -> service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0"));
            assertTrue(renewalStarted.await(10, TimeUnit.SECONDS), "The second request should renew the key");

            Optional<URI> duringRenewal = assertTimeout(Duration.ofSeconds(5),
                    () -> service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0"),
                    "A request must not wait for a renewal while the current key is still valid");
            finishRenewal.countDown();

            assertTrue(duringRenewal.isPresent());
            assertTrue(renewing.get(10, TimeUnit.SECONDS).isPresent());
            service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
        } finally {
            finishRenewal.countDown();
            executor.shutdownNow();
        }

        verify(blobServiceClient, times(2)).getUserDelegationKey(any(), any());
        verify(blobClient, times(2)).generateUserDelegationSas(any(), same(current));
        verify(blobClient, times(2)).generateUserDelegationSas(any(), same(renewed));
    }

    @Test
    void getPresignedDownloadUrl_withEntraId_keepsTheCurrentKeyWhenAnEarlyRenewalFails() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        BlobClient blobClient = mockRegistryBlob(blobServiceClient);
        UserDelegationKey current = new UserDelegationKey().setSignedExpiry(OffsetDateTime.now().plusMinutes(8));
        when(blobServiceClient.getUserDelegationKey(any(), any()))
                .thenReturn(current)
                .thenThrow(new IllegalStateException("token endpoint unavailable"));
        AzureStorageServiceImpl service = buildEntraIdService(blobServiceClient);

        Optional<URI> first = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");
        Optional<URI> second = service.getPresignedDownloadUrl("org", "module", "azure", "1.0.0");

        assertTrue(first.isPresent());
        assertTrue(second.isPresent(), "A failed early renewal must not fail a request the current key still covers");
        verify(blobServiceClient, times(2)).getUserDelegationKey(any(), any());
        verify(blobClient, times(2)).generateUserDelegationSas(any(), same(current));
    }

    private static BlobClient mockRegistryBlob(BlobServiceClient blobServiceClient) {
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        BlobClient blobClient = mock(BlobClient.class);
        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.getBlobUrl()).thenReturn("https://myaccount.blob.core.windows.net/registry/module.zip");
        when(blobClient.generateUserDelegationSas(any(), any())).thenReturn("sig=REDACTED");
        return blobClient;
    }

    private static AzureStorageServiceImpl buildEntraIdService(BlobServiceClient blobServiceClient) {
        return AzureStorageServiceImpl.builder()
                .blobServiceClient(blobServiceClient)
                .gitService(mock(GitService.class))
                .registryHostname("https://registry.terrakube.io")
                .presignedRedirectEnabled(true)
                .presignedUrlExpirySeconds(300)
                .userDelegationSas(true)
                .build();
    }
}
