package io.terrakube.api.plugin.storage.azure;

import com.azure.core.util.BinaryData;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.azure.storage.blob.specialized.BlobInputStream;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import io.terrakube.api.plugin.storage.StorageUnavailableException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AzureStorageTypeServiceImplTest {

    @Mock
    private BlobServiceClient blobServiceClient;
    @Mock
    private BlobContainerClient containerClient;
    @Mock
    private BlobClient blobClient;

    private AzureStorageTypeServiceImpl azureStorageTypeService;

    @BeforeEach
    void setUp() {
        azureStorageTypeService = AzureStorageTypeServiceImpl.builder()
                .blobServiceClient(blobServiceClient)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();
    }

    @Test
    void requestsOnlyTheStatePrefixAndClosesTheStream() throws IOException {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(containerClient.getBlobClient("org1/ws1/terraform.tfstate")).thenReturn(blobClient);
        var options = org.mockito.ArgumentCaptor.forClass(com.azure.storage.blob.options.BlobInputStreamOptions.class);
        BlobInputStream stream = mock(BlobInputStream.class);
        when(blobClient.openInputStream(options.capture())).thenReturn(stream);
        when(stream.readNBytes(5)).thenReturn(new byte[5]);

        assertEquals(5, azureStorageTypeService.readCurrentStatePrefix("org1", "ws1", 5).length);
        assertEquals(0L, options.getValue().getRange().getOffset());
        assertEquals(5L, options.getValue().getRange().getCount());
        verify(stream).close();
    }

    @Test
    void testGetStepOutput() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient("org1/job1/step1.tfoutput")).thenReturn(blobClient);
        byte[] expectedData = "output data".getBytes();
        when(blobClient.downloadContent()).thenReturn(BinaryData.fromBytes(expectedData));

        byte[] result = azureStorageTypeService.getStepOutput("org1", "job1", "step1");

        assertArrayEquals(expectedData, result);
    }

    @Test
    void testUploadTerraformStateJson() {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(containerClient.getBlobClient("org1/ws1/state/hist1.json")).thenReturn(blobClient);

        azureStorageTypeService.uploadTerraformStateJson("org1", "ws1", "{}", "hist1");

        verify(blobClient).upload(any(BinaryData.class), eq(true));
    }

    @Test
    void testUploadState() {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);

        azureStorageTypeService.uploadState("org1", "ws1", "state", "hist1");

        verify(blobClient, times(2)).upload(any(BinaryData.class), eq(true));
    }

    @Test
    void testSaveContext() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient("context/123/context.json")).thenReturn(blobClient);

        azureStorageTypeService.saveContext(123, "{}");

        verify(blobClient).upload(any(BinaryData.class), eq(true));
    }

    @Test
    void testGetContext() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.downloadContent()).thenReturn(BinaryData.fromString("{\"a\":1}"));

        String result = azureStorageTypeService.getContext(123);

        assertEquals("{\"a\":1}", result);
    }

    @Test
    void getContextReturnsEmptyJsonOnNotFound() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        com.azure.storage.blob.models.BlobStorageException notFound = mock(com.azure.storage.blob.models.BlobStorageException.class);
        when(notFound.getStatusCode()).thenReturn(404);
        when(blobClient.downloadContent()).thenThrow(notFound);

        String result = azureStorageTypeService.getContext(123);

        assertEquals("{}", result);
    }

    @Test
    void readThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        when(blobClient.downloadContent()).thenThrow(new RuntimeException("connection reset"));

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> azureStorageTypeService.getContext(123));

        verify(blobClient, times(3)).downloadContent();
    }

    @Test
    void writeThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);
        doThrow(new RuntimeException("connection reset")).when(blobClient).upload(any(BinaryData.class), eq(true));

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> azureStorageTypeService.saveContext(123, "{}"));

        verify(blobClient, times(3)).upload(any(BinaryData.class), eq(true));
    }

    @Test
    void createContentFileUploadsFromATempFileAndDeletesIt() {
        when(blobServiceClient.getBlobContainerClient("content")).thenReturn(containerClient);
        when(containerClient.getBlobClient("content/id1/terraformContent.tar.gz")).thenReturn(blobClient);
        byte[] data = "data".getBytes(StandardCharsets.UTF_8);
        String[] uploadedPath = new String[1];
        doAnswer(invocation -> {
            uploadedPath[0] = invocation.getArgument(0);
            assertArrayEquals(data, Files.readAllBytes(Path.of(uploadedPath[0])));
            return null;
        }).when(blobClient).uploadFromFile(anyString(), eq(true));

        azureStorageTypeService.createContentFile("id1", new ByteArrayInputStream(data));

        verify(containerClient).createIfNotExists();
        verify(blobClient).uploadFromFile(anyString(), eq(true));
        assertFalse(Files.exists(Path.of(uploadedPath[0])));
    }

    @Test
    void createContentFileRetriesATransientFailureFromTheSpooledFile() {
        when(blobServiceClient.getBlobContainerClient("content")).thenReturn(containerClient);
        when(containerClient.getBlobClient("content/id1/terraformContent.tar.gz")).thenReturn(blobClient);
        byte[] data = "data".getBytes(StandardCharsets.UTF_8);
        List<byte[]> attempts = new ArrayList<>();
        String[] uploadedPath = new String[1];
        doAnswer(invocation -> {
            uploadedPath[0] = invocation.getArgument(0);
            attempts.add(Files.readAllBytes(Path.of(uploadedPath[0])));
            if (attempts.size() == 1) {
                throw new RuntimeException("connection reset");
            }
            return null;
        }).when(blobClient).uploadFromFile(anyString(), eq(true));

        azureStorageTypeService.createContentFile("id1", new ByteArrayInputStream(data));

        assertEquals(2, attempts.size());
        assertArrayEquals(data, attempts.get(1));
        assertFalse(Files.exists(Path.of(uploadedPath[0])));
    }

    @Test
    void createContentFileFailsWithoutUploadingWhenTheRequestBodyCannotBeRead() {
        InputStream failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };

        StorageUnavailableException e = assertThrows(StorageUnavailableException.class,
                () -> azureStorageTypeService.createContentFile("id1", failing));

        assertEquals("Unable to read uploaded content for id1", e.getMessage());
        verifyNoInteractions(blobServiceClient);
    }

    @Test
    void testDeleteModuleStorage() {
        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        BlobItem blobItem = mock(BlobItem.class);
        when(blobItem.getName()).thenReturn("file1");
        
        com.azure.core.http.rest.PagedIterable<BlobItem> pagedIterable = mock(com.azure.core.http.rest.PagedIterable.class);
        when(pagedIterable.iterator()).thenReturn(Collections.singletonList(blobItem).iterator());
        when(containerClient.listBlobs(any(ListBlobsOptions.class), any())).thenReturn(pagedIterable);
        
        when(containerClient.getBlobClient("file1")).thenReturn(blobClient);

        azureStorageTypeService.deleteModuleStorage("org", "mod", "prov");

        verify(blobClient).delete();
    }

    @Test
    void aTagMoveDeletesOnlyTheLegacyZip() {
        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.exists()).thenReturn(true);
        when(containerClient.getBlobClient("org/mod/prov/1.0.0/module.zip")).thenReturn(blobClient);

        azureStorageTypeService.deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", null);

        verify(blobClient).deleteIfExists();
        verify(containerClient, never()).listBlobs(any(ListBlobsOptions.class), any());
    }

    @Test
    void deletingARowRemovesItsCommitArchivesAndTheLegacyZip() {
        String row = "4d85165f-0e99-4d45-bdcc-6b6bf4577f27";
        String folder = "org/mod/prov/1.0.0/" + row + "/";
        when(blobServiceClient.getBlobContainerClient("registry")).thenReturn(containerClient);
        when(containerClient.exists()).thenReturn(true);
        when(containerClient.getBlobClient("org/mod/prov/1.0.0/module.zip")).thenReturn(blobClient);

        BlobItem blobItem = mock(BlobItem.class);
        when(blobItem.getName()).thenReturn(folder + "commit/folder/module.zip");
        com.azure.core.http.rest.PagedIterable<BlobItem> blobs = mock(com.azure.core.http.rest.PagedIterable.class);
        when(blobs.iterator()).thenReturn(Collections.singletonList(blobItem).iterator());
        when(containerClient.listBlobs(argThat(options -> options.getPrefix().equals(folder)),
                any())).thenReturn(blobs);
        BlobClient archive = mock(BlobClient.class);
        when(containerClient.getBlobClient(folder + "commit/folder/module.zip")).thenReturn(archive);

        azureStorageTypeService.deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", row);

        verify(archive).delete();
        verify(blobClient).deleteIfExists();
    }

    @Test
    void testMigrateToOrganization() {
        when(blobServiceClient.getBlobContainerClient(anyString())).thenReturn(containerClient);
        BlobItem blobItem = mock(BlobItem.class);
        when(blobItem.getName()).thenReturn("org1/ws1/file1");
        
        com.azure.core.http.rest.PagedIterable<BlobItem> pagedIterable = mock(com.azure.core.http.rest.PagedIterable.class);
        // Both stream() and forEach are used by PagedIterable sometimes, but the implementation uses forEach
        doAnswer(invocation -> {
            java.util.function.Consumer<? super BlobItem> consumer = invocation.getArgument(0);
            consumer.accept(blobItem);
            return null;
        }).when(pagedIterable).forEach(any(java.util.function.Consumer.class));
        
        when(containerClient.listBlobs(any(ListBlobsOptions.class), any())).thenReturn(pagedIterable);
        
        BlobClient sourceBlobClient = mock(BlobClient.class);
        BlobClient targetBlobClient = mock(BlobClient.class);
        when(containerClient.getBlobClient("org1/ws1/file1")).thenReturn(sourceBlobClient);
        when(containerClient.getBlobClient("org2/ws1/file1")).thenReturn(targetBlobClient);
        when(sourceBlobClient.downloadContent()).thenReturn(BinaryData.fromString("data"));

        boolean result = azureStorageTypeService.migrateToOrganization("org1", "ws1", "org2");

        assertTrue(result);
        verify(targetBlobClient, atLeastOnce()).upload(any(BinaryData.class), eq(true));
    }

    @Test
    void testPolicyEvaluationLifecycle() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.exists()).thenReturn(true);
        String uri = "policy-evaluations/123/violations.json";
        String json = "{\"violations\":[]}";

        when(containerClient.getBlobClient(uri)).thenReturn(blobClient);
        when(blobClient.exists()).thenReturn(true);
        when(blobClient.downloadContent()).thenReturn(BinaryData.fromString(json));

        azureStorageTypeService.uploadPolicyEvaluation(uri, json);
        verify(blobClient).upload(any(BinaryData.class), eq(true));

        String retrieved = azureStorageTypeService.getPolicyEvaluation(uri);
        assertEquals(json, retrieved);

        azureStorageTypeService.deletePolicyEvaluation(uri);
        verify(blobClient).delete();
    }

    @Test
    void testSpooledContextPatchLifecycle() {
        String orgId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String phase = "plan";
        String blobName = "context-spool/org1/job1/step1-plan.json.gz";
        byte[] data = "dummy-gzipped-bytes".getBytes(StandardCharsets.UTF_8);

        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(blobName)).thenReturn(blobClient);

        // 1. Get
        when(blobClient.downloadContent()).thenReturn(BinaryData.fromBytes(data));
        byte[] retrieved = azureStorageTypeService.getSpooledContextPatch(orgId, jobId, stepId, phase);
        assertArrayEquals(data, retrieved);

        // 2. Has
        when(blobClient.exists()).thenReturn(true);
        assertTrue(azureStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));

        // 3. Delete
        azureStorageTypeService.deleteSpooledContextPatch(orgId, jobId, stepId, phase);
        verify(blobClient).deleteIfExists();

        // 4. Missing key returns null / false
        when(blobClient.exists()).thenReturn(false);
        assertFalse(azureStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));
    }

    // ----- plan artifacts (same container as state, under plan-artifacts/)

    private void containerListsBlobs(String container, String... names) {
        when(blobServiceClient.getBlobContainerClient(container)).thenReturn(containerClient);
        com.azure.core.http.rest.PagedIterable<BlobItem> paged = mock(com.azure.core.http.rest.PagedIterable.class);
        java.util.List<BlobItem> items = new java.util.ArrayList<>();
        for (String name : names) {
            BlobItem item = mock(BlobItem.class);
            when(item.getName()).thenReturn(name);
            items.add(item);
            when(containerClient.getBlobClient(name)).thenReturn(blobClient);
        }
        when(paged.iterator()).thenReturn(items.iterator());
        when(containerClient.listBlobs(any(ListBlobsOptions.class), any())).thenReturn(paged);
    }

    @Test
    void deletingAJobsArtifactsRemovesOnlyThatJobsPrefixInTheStateContainer() {
        containerListsBlobs("tfstate", "plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz");

        azureStorageTypeService.deleteJobArtifacts("org1", "ws1", 12);

        org.mockito.ArgumentCaptor<ListBlobsOptions> options = org.mockito.ArgumentCaptor.forClass(ListBlobsOptions.class);
        verify(containerClient).listBlobs(options.capture(), any());
        assertEquals("plan-artifacts/org1/ws1/12/", options.getValue().getPrefix());
        verify(blobClient).delete();
    }

    @Test
    void deletingAWorkspaceAlsoRemovesItsArtifacts() {
        containerListsBlobs("tfstate");

        azureStorageTypeService.deleteWorkspaceStateData("org1", "ws1");

        org.mockito.ArgumentCaptor<ListBlobsOptions> options = org.mockito.ArgumentCaptor.forClass(ListBlobsOptions.class);
        verify(containerClient, times(2)).listBlobs(options.capture(), any());
        assertEquals(java.util.List.of("org1/ws1", "plan-artifacts/org1/ws1/"),
                options.getAllValues().stream().map(ListBlobsOptions::getPrefix).toList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void listsTheOutputPartsOfAStepWithTheirSizes() {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        com.azure.core.http.rest.PagedIterable<com.azure.storage.blob.models.BlobItem> paged = mock(com.azure.core.http.rest.PagedIterable.class);
        java.util.List<com.azure.storage.blob.models.BlobItem> items = java.util.List.of(
                new com.azure.storage.blob.models.BlobItem().setName("org1/job1/step1.parts/000001.part")
                        .setProperties(new com.azure.storage.blob.models.BlobItemProperties().setContentLength(5L)),
                new com.azure.storage.blob.models.BlobItem().setName("org1/job1/step1.parts/000002.part")
                        .setProperties(new com.azure.storage.blob.models.BlobItemProperties().setContentLength(7L)));
        doAnswer(invocation -> {
            items.forEach(invocation.<java.util.function.Consumer<com.azure.storage.blob.models.BlobItem>>getArgument(0));
            return null;
        }).when(paged).forEach(any());
        when(containerClient.listBlobs(any(ListBlobsOptions.class), any())).thenReturn(paged);

        var parts = azureStorageTypeService.listStepOutputParts("org1", "job1", "step1");

        assertEquals(java.util.List.of(new io.terrakube.api.plugin.storage.model.StepOutputPart("000001.part", 5),
                new io.terrakube.api.plugin.storage.model.StepOutputPart("000002.part", 7)), parts);
        org.mockito.ArgumentCaptor<ListBlobsOptions> options = org.mockito.ArgumentCaptor.forClass(ListBlobsOptions.class);
        verify(containerClient).listBlobs(options.capture(), any());
        assertEquals("org1/job1/step1.parts/", options.getValue().getPrefix());
    }

    @Test
    void anOutputPartNameThatIsNotGeneratedIsRefusedBeforeStorageIsAsked() {
        assertThrows(java.io.IOException.class, () -> azureStorageTypeService.openStepOutputPart("org1", "job1", "step1", "../../state/terraform.tfstate", 0, 4));

        verify(containerClient, never()).getBlobClient(any());
    }

    @Test
    void opensARangeOfOneOutputPart() throws java.io.IOException {
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient("org1/job1/step1.parts/000002.part")).thenReturn(blobClient);
        com.azure.storage.blob.specialized.BlobInputStream stream = mock(com.azure.storage.blob.specialized.BlobInputStream.class);
        org.mockito.ArgumentCaptor<com.azure.storage.blob.options.BlobInputStreamOptions> options =
                org.mockito.ArgumentCaptor.forClass(com.azure.storage.blob.options.BlobInputStreamOptions.class);
        when(blobClient.openInputStream(options.capture())).thenReturn(stream);

        assertSame(stream, azureStorageTypeService.openStepOutputPart("org1", "job1", "step1", "000002.part", 3, 4));

        assertEquals(3L, options.getValue().getRange().getOffset());
        assertEquals(4L, options.getValue().getRange().getCount());
    }

    @Test
    void testCurrentTerraformStateLifecycle() {
        byte[] stateData = "{\"version\":4}".getBytes(StandardCharsets.UTF_8);
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(containerClient.getBlobClient("org1/ws1/terraform.tfstate")).thenReturn(blobClient);

        azureStorageTypeService.saveCurrentTerraformState("org1", "ws1", stateData);
        verify(blobClient).upload(any(BinaryData.class), eq(true));

        when(blobClient.downloadContent()).thenReturn(BinaryData.fromBytes(stateData));
        assertArrayEquals(stateData, azureStorageTypeService.getCurrentTerraformState("org1", "ws1"));

        azureStorageTypeService.deleteCurrentTerraformState("org1", "ws1");
        verify(blobClient).deleteIfExists();
    }

    @Test
    void savesReadsAndDeletesPlanPlanJsonAndOutputs() {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(blobServiceClient.getBlobContainerClient("tfoutput")).thenReturn(containerClient);
        when(containerClient.getBlobClient(anyString())).thenReturn(blobClient);

        azureStorageTypeService.saveTerraformPlan("org1", "ws1", "10", "step1",
                new ByteArrayInputStream("plan".getBytes(StandardCharsets.UTF_8)), 4);
        azureStorageTypeService.saveTerraformPlanJson("org1", "ws1", "10", "step1",
                new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)), 2);
        azureStorageTypeService.saveStepOutput("org1", "10", "step1",
                new ByteArrayInputStream("log".getBytes(StandardCharsets.UTF_8)), 3);
        azureStorageTypeService.saveStepOutputPart("org1", "10", "step1", 1,
                new ByteArrayInputStream("part".getBytes(StandardCharsets.UTF_8)), 4);

        verify(containerClient).getBlobClient("org1/ws1/10/step1/terraformLibrary.tfPlan");
        verify(containerClient).getBlobClient("org1/ws1/10/step1/terraformLibrary.tfPlan.json");
        verify(containerClient).getBlobClient("org1/10/step1.tfoutput");
        verify(containerClient).getBlobClient("org1/10/step1.parts/000001.part");
        verify(blobClient, times(4)).uploadFromFile(anyString(), eq(true));

        when(blobClient.downloadContent()).thenReturn(BinaryData.fromString("{\"v\":1}"));
        assertEquals("{\"v\":1}", new String(azureStorageTypeService.getTerraformPlanJson("org1", "ws1", "10", "step1"), StandardCharsets.UTF_8));

        azureStorageTypeService.deleteStepOutputPart("org1", "10", "step1", 1);
        verify(blobClient).deleteIfExists();
    }

    @Test
    void generatesSasUrlsFallsBackOnErrorAndStreamsArtifacts() {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        when(containerClient.getBlobClient("plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz")).thenReturn(blobClient);
        when(blobClient.getBlobUrl()).thenReturn("https://acct.blob.core.windows.net/tfstate/plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz");
        when(blobClient.generateSas(any(BlobServiceSasSignatureValues.class))).thenReturn("sv=2024&sig=abc");

        Optional<PresignedUrl> uploadUrl = azureStorageTypeService.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(uploadUrl.isPresent());
        assertEquals("PUT", uploadUrl.get().method());
        assertEquals("BlockBlob", uploadUrl.get().headers().get("x-ms-blob-type"));
        assertTrue(uploadUrl.get().url().contains("?sv=2024&sig=abc"));

        Optional<PresignedUrl> downloadUrl = azureStorageTypeService.generateArtifactDownloadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(downloadUrl.isPresent());
        assertEquals("GET", downloadUrl.get().method());

        when(blobClient.generateSas(any(BlobServiceSasSignatureValues.class)))
                .thenThrow(new IllegalStateException("No account key"));
        assertTrue(azureStorageTypeService.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15)).isEmpty());

        BlobInputStream stream = mock(BlobInputStream.class);
        when(blobClient.openInputStream()).thenReturn(stream);
        assertSame(stream, azureStorageTypeService.openJobArtifactsStream("org1", "ws1", 12).orElseThrow());

        BlobStorageException notFound = mock(BlobStorageException.class);
        when(notFound.getStatusCode()).thenReturn(404);
        when(blobClient.openInputStream()).thenThrow(notFound);
        assertTrue(azureStorageTypeService.openJobArtifactsStream("org1", "ws1", 12).isEmpty());
    }

    @Test
    void cachesVerifiesAndServesBinariesReadOnly() throws IOException {
        when(blobServiceClient.getBlobContainerClient("tfbinary")).thenReturn(containerClient);
        BlobClient binClient = mock(BlobClient.class);
        BlobClient sumClient = mock(BlobClient.class);
        when(containerClient.getBlobClient("terraform/1.9.5/linux_amd64/terraform")).thenReturn(binClient);
        when(containerClient.getBlobClient("terraform/1.9.5/linux_amd64/terraform.sha256")).thenReturn(sumClient);

        Path binFile = Files.createTempFile("az-bin-", ".tmp");
        try {
            Files.writeString(binFile, "binary-data");
            azureStorageTypeService.saveCachedBinary("terraform", "1.9.5", "linux", "amd64", binFile, "abc123");
            verify(binClient).uploadFromFile(binFile.toString(), true);
            verify(sumClient).upload(any(BinaryData.class), eq(true));
        } finally {
            Files.deleteIfExists(binFile);
        }

        when(binClient.exists()).thenReturn(true);
        when(sumClient.exists()).thenReturn(true);
        assertTrue(azureStorageTypeService.cachedBinaryExists("terraform", "1.9.5", "linux", "amd64"));

        when(sumClient.downloadContent()).thenReturn(BinaryData.fromString("abc123"));
        assertEquals(Optional.of("abc123"), azureStorageTypeService.getCachedBinaryChecksum("terraform", "1.9.5", "linux", "amd64"));

        when(binClient.getBlobUrl()).thenReturn("https://acct.blob.core.windows.net/tfbinary/terraform/1.9.5/linux_amd64/terraform");
        when(binClient.generateSas(any(BlobServiceSasSignatureValues.class))).thenReturn("sv=2024&sig=bin");
        assertEquals("https://acct.blob.core.windows.net/tfbinary/terraform/1.9.5/linux_amd64/terraform?sv=2024&sig=bin",
                azureStorageTypeService.generateBinaryDownloadUrl("terraform", "1.9.5", "linux", "amd64", Duration.ofMinutes(15))
                        .orElseThrow().url());
    }

    @Test
    void writesWriteOnceStateHistoryWithoutTouchingLiveStateAndThrowsConflictOnDuplicate() throws IOException {
        when(blobServiceClient.getBlobContainerClient("tfstate")).thenReturn(containerClient);
        BlobClient jsonClient = mock(BlobClient.class);
        BlobClient rawClient = mock(BlobClient.class);
        BlobClient dupClient = mock(BlobClient.class);
        when(containerClient.getBlobClient("org1/ws1/state/hist-1.json")).thenReturn(jsonClient);
        when(containerClient.getBlobClient("org1/ws1/state/hist-1.raw.json")).thenReturn(rawClient);
        when(containerClient.getBlobClient("org1/ws1/state/hist-dup.raw.json")).thenReturn(dupClient);

        Path stateFile = Files.createTempFile("az-state-", ".json");
        try {
            Files.writeString(stateFile, "{\"version\":4}");
            azureStorageTypeService.saveTerraformStateJsonHistory("org1", "ws1", "hist-1", stateFile, 13L);
            azureStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-1", stateFile, 13L);

            verify(jsonClient).uploadFromFile(eq(stateFile.toString()), isNull(), any(BlobHttpHeaders.class),
                    isNull(), isNull(), argThat((BlobRequestConditions c) -> "*".equals(c.getIfNoneMatch())), isNull());
            verify(rawClient).uploadFromFile(eq(stateFile.toString()), isNull(), any(BlobHttpHeaders.class),
                    isNull(), isNull(), argThat((BlobRequestConditions c) -> "*".equals(c.getIfNoneMatch())), isNull());
            verify(containerClient, never()).getBlobClient("org1/ws1/terraform.tfstate");

            BlobStorageException conflict = mock(BlobStorageException.class);
            when(conflict.getStatusCode()).thenReturn(409);
            doThrow(conflict).when(dupClient).uploadFromFile(anyString(), isNull(), any(BlobHttpHeaders.class),
                    isNull(), isNull(), any(BlobRequestConditions.class), isNull());

            assertThrows(StateHistoryAlreadyExistsException.class,
                    () -> azureStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-dup", stateFile, 13L));
            verify(dupClient, times(1)).uploadFromFile(anyString(), isNull(), any(BlobHttpHeaders.class),
                    isNull(), isNull(), any(BlobRequestConditions.class), isNull());
        } finally {
            Files.deleteIfExists(stateFile);
        }
    }
}
