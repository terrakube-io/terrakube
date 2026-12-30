package io.terrakube.api.plugin.storage.gcp;

import com.google.api.gax.paging.Page;
import com.google.cloud.storage.*;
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
import java.net.URI;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GcpStorageTypeServiceImplTest {

    @Mock
    private Storage storage;
    @Mock
    private Blob blob;

    private GcpStorageTypeServiceImpl gcpStorageTypeService;
    private final String bucketName = "test-bucket";

    @BeforeEach
    void setUp() {
        gcpStorageTypeService = GcpStorageTypeServiceImpl.builder()
                .storage(storage)
                .bucketName(bucketName)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();
    }

    @Test
    void limitsTheStateChannelAndClosesItAfterShortReads() throws IOException {
        var channel = mock(com.google.cloud.ReadChannel.class);
        when(storage.get(BlobId.of(bucketName, "tfstate/org1/ws1/terraform.tfstate/default.tfstate"))).thenReturn(blob);
        when(blob.reader()).thenReturn(channel);
        when(channel.read(any(java.nio.ByteBuffer.class))).thenAnswer(call -> {
            java.nio.ByteBuffer buffer = call.getArgument(0);
            buffer.put((byte) 7);
            return 1;
        });

        assertArrayEquals(new byte[]{7, 7, 7}, gcpStorageTypeService.readCurrentStatePrefix("org1", "ws1", 3));
        verify(channel).limit(3L);
        verify(channel, times(3)).read(any(java.nio.ByteBuffer.class));
        verify(channel).close();
    }

    @Test
    void testGetStepOutput() {
        byte[] expectedData = "output data".getBytes();
        when(storage.get(any(BlobId.class))).thenReturn(blob);
        when(blob.getContent()).thenReturn(expectedData);

        byte[] result = gcpStorageTypeService.getStepOutput("org1", "job1", "step1");

        assertArrayEquals(expectedData, result);
        verify(storage).get(BlobId.of(bucketName, "tfoutput/org1/job1/step1.tfoutput"));
    }

    @Test
    void testUploadTerraformStateJson() {
        gcpStorageTypeService.uploadTerraformStateJson("org1", "ws1", "{}", "hist1");

        verify(storage).create(any(BlobInfo.class), any(byte[].class));
    }

    @Test
    void testUploadStateUpdate() throws IOException {
        when(storage.get(BlobId.of(bucketName, "tfstate/org1/ws1/terraform.tfstate/default.tfstate"))).thenReturn(blob);
        com.google.cloud.WriteChannel channel = mock(com.google.cloud.WriteChannel.class);
        when(blob.writer()).thenReturn(channel);

        gcpStorageTypeService.uploadState("org1", "ws1", "state", "hist1");

        verify(channel).write(any());
        verify(channel).close();
        verify(storage).create(any(BlobInfo.class), any(byte[].class)); // raw history
    }

    @Test
    void testSaveContextNew() {
        when(storage.get(any(BlobId.class))).thenReturn(null);

        gcpStorageTypeService.saveContext(123, "{}");

        verify(storage).create(any(BlobInfo.class), any(byte[].class));
    }

    @Test
    void testGetContext() {
        when(storage.get(any(BlobId.class))).thenReturn(blob);
        when(blob.getContent()).thenReturn("{\"a\":1}".getBytes(StandardCharsets.UTF_8));

        String result = gcpStorageTypeService.getContext(123);

        assertEquals("{\"a\":1}", result);
    }

    @Test
    void getContextReturnsEmptyJsonOnNotFound() {
        when(storage.get(any(BlobId.class))).thenReturn(null);

        String result = gcpStorageTypeService.getContext(123);

        assertEquals("{}", result);
    }

    @Test
    void readThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(storage.get(any(BlobId.class))).thenThrow(new StorageException(503, "Service unavailable"));

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> gcpStorageTypeService.getContext(123));

        verify(storage, times(3)).get(any(BlobId.class));
    }

    @Test
    void writeThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(storage.get(any(BlobId.class))).thenReturn(null);
        when(storage.create(any(BlobInfo.class), any(byte[].class))).thenThrow(new StorageException(503, "Service unavailable"));

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> gcpStorageTypeService.saveContext(123, "{}"));

        verify(storage, times(3)).create(any(BlobInfo.class), any(byte[].class));
    }

    @Test
    void createContentFileUploadsFromATempFileAndDeletesIt() throws IOException {
        byte[] data = "data".getBytes(StandardCharsets.UTF_8);
        Path[] uploadedPath = new Path[1];
        when(storage.createFrom(any(BlobInfo.class), any(Path.class))).thenAnswer(invocation -> {
            uploadedPath[0] = invocation.getArgument(1);
            assertArrayEquals(data, Files.readAllBytes(uploadedPath[0]));
            return blob;
        });

        gcpStorageTypeService.createContentFile("id1", new ByteArrayInputStream(data));

        verify(storage).createFrom(argThat((BlobInfo info) ->
                info.getBlobId().equals(BlobId.of(bucketName, "content/id1/terraformContent.tar.gz")) &&
                "application/gzip".equals(info.getContentType())
        ), any(Path.class));
        assertFalse(Files.exists(uploadedPath[0]));
    }

    @Test
    void createContentFileRetriesATransientFailureFromTheSpooledFile() throws IOException {
        byte[] data = "data".getBytes(StandardCharsets.UTF_8);
        List<byte[]> attempts = new ArrayList<>();
        Path[] uploadedPath = new Path[1];
        when(storage.createFrom(any(BlobInfo.class), any(Path.class))).thenAnswer(invocation -> {
            uploadedPath[0] = invocation.getArgument(1);
            attempts.add(Files.readAllBytes(uploadedPath[0]));
            if (attempts.size() == 1) {
                throw new RuntimeException("connection reset");
            }
            return blob;
        });

        gcpStorageTypeService.createContentFile("id1", new ByteArrayInputStream(data));

        assertEquals(2, attempts.size());
        assertArrayEquals(data, attempts.get(1));
        assertFalse(Files.exists(uploadedPath[0]));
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
                () -> gcpStorageTypeService.createContentFile("id1", failing));

        assertEquals("Unable to read uploaded content for id1", e.getMessage());
        verifyNoInteractions(storage);
    }

    @Test
    void testDeleteModuleStorage() {
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(Collections.singletonList(blob));
        when(blob.getName()).thenReturn("file1");
        when(blob.getBlobId()).thenReturn(BlobId.of(bucketName, "file1"));
        
        when(storage.list(eq(bucketName), any(), any())).thenReturn(page);

        gcpStorageTypeService.deleteModuleStorage("org", "mod", "prov");

        verify(storage).delete(BlobId.of(bucketName, "file1"));
    }

    @Test
    void aTagMoveDeletesOnlyTheLegacyZip() {
        gcpStorageTypeService.deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", null);

        verify(storage).delete(BlobId.of(bucketName, "registry/org/mod/prov/1.0.0/module.zip"));
        verifyNoMoreInteractions(storage);
    }

    @Test
    void deletingARowRemovesItsCommitArchivesAndTheLegacyZip() {
        String row = "4d85165f-0e99-4d45-bdcc-6b6bf4577f27";
        String folder = "registry/org/mod/prov/1.0.0/" + row + "/";
        BlobId archive = BlobId.of(bucketName, folder + "commit/folder/module.zip");
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(Collections.singletonList(blob));
        when(blob.getName()).thenReturn(archive.getName());
        when(blob.getBlobId()).thenReturn(archive);
        when(storage.list(bucketName, Storage.BlobListOption.currentDirectory(),
                Storage.BlobListOption.prefix(folder))).thenReturn(page);

        gcpStorageTypeService.deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", row);

        verify(storage).list(eq(bucketName), any(), any());
        verify(storage).delete(archive);
        verify(storage).delete(BlobId.of(bucketName, "registry/org/mod/prov/1.0.0/module.zip"));
        verifyNoMoreInteractions(storage);
    }

    @Test
    void testMigrateToOrganization() {
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(Collections.singletonList(blob));
        when(blob.getName()).thenReturn("tfoutput/org1/ws1/file1");
        when(blob.getBlobId()).thenReturn(BlobId.of(bucketName, "tfoutput/org1/ws1/file1"));

        when(storage.list(eq(bucketName), any(), any())).thenReturn(page);
        
        CopyWriter copyWriter = mock(CopyWriter.class);
        when(storage.copy(any(Storage.CopyRequest.class))).thenReturn(copyWriter);

        boolean result = gcpStorageTypeService.migrateToOrganization("org1", "ws1", "org2");

        assertTrue(result);
        verify(storage, atLeastOnce()).copy(any(Storage.CopyRequest.class));
    }

    @Test
    void testPolicyEvaluationLifecycle() {
        String uri = "policy-evaluations/123/violations.json";
        String json = "{\"violations\":[]}";

        gcpStorageTypeService.uploadPolicyEvaluation(uri, json);
        verify(storage).create(any(BlobInfo.class), eq(json.getBytes(StandardCharsets.UTF_8)));

        Blob blob = mock(Blob.class);
        when(storage.get(BlobId.of(bucketName, uri))).thenReturn(blob);
        when(blob.getContent()).thenReturn(json.getBytes(StandardCharsets.UTF_8));

        String retrieved = gcpStorageTypeService.getPolicyEvaluation(uri);
        assertEquals(json, retrieved);

        gcpStorageTypeService.deletePolicyEvaluation(uri);
        verify(storage).delete(BlobId.of(bucketName, uri));
    }

    @Test
    void testSpooledContextPatchLifecycle() {
        String orgId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String phase = "plan";
        String key = "context-spool/org1/job1/step1-plan.json.gz";
        byte[] data = "dummy-gzipped-bytes".getBytes(StandardCharsets.UTF_8);

        // 1. Get
        Blob blobMock = mock(Blob.class);
        when(storage.get(BlobId.of(bucketName, key))).thenReturn(blobMock);
        when(blobMock.getContent()).thenReturn(data);

        byte[] retrieved = gcpStorageTypeService.getSpooledContextPatch(orgId, jobId, stepId, phase);
        assertArrayEquals(data, retrieved);

        // 2. Has
        when(blobMock.exists()).thenReturn(true);
        assertTrue(gcpStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));

        // 3. Delete
        gcpStorageTypeService.deleteSpooledContextPatch(orgId, jobId, stepId, phase);
        verify(storage).delete(BlobId.of(bucketName, key));

        // 4. Missing key returns null / false
        when(storage.get(BlobId.of(bucketName, key))).thenReturn(null);
        assertFalse(gcpStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));
        assertNull(gcpStorageTypeService.getSpooledContextPatch(orgId, jobId, stepId, phase));
    }

    // ----- plan artifacts (plan-artifacts/<organization>/<workspace>/<job>/...)

    @Test
    void deletingAJobsArtifactsRemovesOnlyThatJobsPrefix() {
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(Collections.singletonList(blob));
        when(blob.getName()).thenReturn("plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz");
        when(blob.getBlobId()).thenReturn(BlobId.of(bucketName, "plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz"));
        when(storage.list(eq(bucketName), any(), any())).thenReturn(page);

        gcpStorageTypeService.deleteJobArtifacts("org1", "ws1", 12);

        verify(storage).delete(BlobId.of(bucketName, "plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz"));
    }

    @Test
    void deletingAWorkspaceAlsoRemovesItsArtifacts() {
        Page<Blob> empty = mock(Page.class);
        when(empty.iterateAll()).thenReturn(Collections.emptyList());
        when(storage.list(eq(bucketName), any(), any())).thenReturn(empty);

        gcpStorageTypeService.deleteWorkspaceStateData("org1", "ws1");

        // state, then plan artifacts
        verify(storage, times(2)).list(eq(bucketName), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void listsTheOutputPartsOfAStepWithTheirSizes() {
        Blob first = mock(Blob.class);
        Blob second = mock(Blob.class);
        when(first.getName()).thenReturn("tfoutput/org1/job1/step1.parts/000001.part");
        when(first.getSize()).thenReturn(5L);
        when(second.getName()).thenReturn("tfoutput/org1/job1/step1.parts/000002.part");
        when(second.getSize()).thenReturn(7L);
        com.google.api.gax.paging.Page<Blob> page = mock(com.google.api.gax.paging.Page.class);
        when(page.iterateAll()).thenReturn(java.util.List.of(first, second));
        when(storage.list(eq(bucketName), any(Storage.BlobListOption[].class))).thenReturn(page);

        var parts = gcpStorageTypeService.listStepOutputParts("org1", "job1", "step1");

        assertEquals(java.util.List.of(new io.terrakube.api.plugin.storage.model.StepOutputPart("000001.part", 5),
                new io.terrakube.api.plugin.storage.model.StepOutputPart("000002.part", 7)), parts);
    }

    @Test
    void opensARangeOfOneOutputPart() throws IOException {
        when(storage.get(BlobId.of(bucketName, "tfoutput/org1/job1/step1.parts/000002.part"))).thenReturn(blob);
        com.google.cloud.ReadChannel reader = mock(com.google.cloud.ReadChannel.class);
        when(blob.reader()).thenReturn(reader);

        try (java.io.InputStream in = gcpStorageTypeService.openStepOutputPart("org1", "job1", "step1", "000002.part", 3, 4)) {
            assertNotNull(in);
        }

        verify(reader).seek(3L);
        verify(reader).limit(7L);
    }

    @Test
    void anOutputPartNameThatIsNotGeneratedIsRefusedBeforeStorageIsAsked() {
        assertThrows(IOException.class, () -> gcpStorageTypeService.openStepOutputPart("org1", "job1", "step1", "../../state/terraform.tfstate", 0, 4));

        verify(storage, never()).get(any(BlobId.class));
    }

    @Test
    void aMissingPartIsAnError() {
        when(storage.get(any(BlobId.class))).thenReturn(null);

        assertThrows(IOException.class, () -> gcpStorageTypeService.openStepOutputPart("org1", "job1", "step1", "000002.part", 0, 4));
    }

    @Test
    void testCurrentTerraformStateLifecycle() {
        byte[] stateData = "{\"version\":4}".getBytes(StandardCharsets.UTF_8);
        String key = "tfstate/org1/ws1/terraform.tfstate/default.tfstate";

        when(storage.get(BlobId.of(bucketName, key))).thenReturn(null);
        gcpStorageTypeService.saveCurrentTerraformState("org1", "ws1", stateData);
        verify(storage).create(argThat((BlobInfo info) ->
                info.getBlobId().equals(BlobId.of(bucketName, key))
                        && "application/json".equals(info.getContentType())
        ), eq(stateData));

        when(storage.get(BlobId.of(bucketName, key))).thenReturn(blob);
        when(blob.getContent()).thenReturn(stateData);
        assertArrayEquals(stateData, gcpStorageTypeService.getCurrentTerraformState("org1", "ws1"));

        gcpStorageTypeService.deleteCurrentTerraformState("org1", "ws1");
        verify(storage).delete(BlobId.of(bucketName, key));
    }

    @Test
    void savesReadsAndDeletesPlanPlanJsonAndOutputs() throws IOException {
        gcpStorageTypeService.saveTerraformPlan("org1", "ws1", "10", "step1",
                new ByteArrayInputStream("plan".getBytes(StandardCharsets.UTF_8)), 4);
        gcpStorageTypeService.saveTerraformPlanJson("org1", "ws1", "10", "step1",
                new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)), 2);
        gcpStorageTypeService.saveStepOutput("org1", "10", "step1",
                new ByteArrayInputStream("out".getBytes(StandardCharsets.UTF_8)), 3);
        gcpStorageTypeService.saveStepOutputPart("org1", "10", "step1", 1,
                new ByteArrayInputStream("part".getBytes(StandardCharsets.UTF_8)), 4);

        verify(storage).createFrom(argThat((BlobInfo b) ->
                "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan".equals(b.getBlobId().getName())), any(Path.class));
        verify(storage).createFrom(argThat((BlobInfo b) ->
                "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan.json".equals(b.getBlobId().getName())), any(Path.class));
        verify(storage).createFrom(argThat((BlobInfo b) ->
                "tfoutput/org1/10/step1.tfoutput".equals(b.getBlobId().getName())), any(Path.class));
        verify(storage).createFrom(argThat((BlobInfo b) ->
                "tfoutput/org1/10/step1.parts/000001.part".equals(b.getBlobId().getName())), any(Path.class));

        when(storage.get(BlobId.of(bucketName, "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan.json"))).thenReturn(blob);
        when(blob.getContent()).thenReturn("{\"v\":1}".getBytes(StandardCharsets.UTF_8));
        assertEquals("{\"v\":1}", new String(gcpStorageTypeService.getTerraformPlanJson("org1", "ws1", "10", "step1"), StandardCharsets.UTF_8));

        gcpStorageTypeService.deleteStepOutputPart("org1", "10", "step1", 1);
        verify(storage).delete(BlobId.of(bucketName, "tfoutput/org1/10/step1.parts/000001.part"));
    }

    @Test
    void generatesSignedUrlsFallsBackOnErrorAndStreamsArtifacts() throws Exception {
        when(storage.signUrl(any(BlobInfo.class), anyLong(), any(TimeUnit.class), any(Storage.SignUrlOption[].class)))
                .thenReturn(URI.create("https://storage.googleapis.com/signed").toURL());

        Optional<PresignedUrl> uploadUrl = gcpStorageTypeService.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(uploadUrl.isPresent());
        assertEquals("PUT", uploadUrl.get().method());
        assertEquals("application/gzip", uploadUrl.get().headers().get("Content-Type"));

        Optional<PresignedUrl> downloadUrl = gcpStorageTypeService.generateArtifactDownloadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(downloadUrl.isPresent());
        assertEquals("GET", downloadUrl.get().method());

        when(storage.signUrl(any(BlobInfo.class), anyLong(), any(TimeUnit.class), any(Storage.SignUrlOption[].class)))
                .thenThrow(new IllegalStateException("No signing key"));
        assertTrue(gcpStorageTypeService.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15)).isEmpty());

        gcpStorageTypeService.saveJobArtifactsStream("org1", "ws1", 12,
                new ByteArrayInputStream("tar".getBytes(StandardCharsets.UTF_8)), 3);
        verify(storage).createFrom(argThat((BlobInfo b) ->
                "plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz".equals(b.getBlobId().getName())), any(Path.class));

        when(storage.get(BlobId.of(bucketName, "plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz"))).thenReturn(blob);
        when(blob.exists()).thenReturn(true);
        com.google.cloud.ReadChannel reader = mock(com.google.cloud.ReadChannel.class);
        when(blob.reader()).thenReturn(reader);
        assertTrue(gcpStorageTypeService.openJobArtifactsStream("org1", "ws1", 12).isPresent());

        when(storage.get(BlobId.of(bucketName, "plan-artifacts/org1/ws1/99/plan-artifacts.tar.gz"))).thenReturn(null);
        assertTrue(gcpStorageTypeService.openJobArtifactsStream("org1", "ws1", 99).isEmpty());
    }

    @Test
    void cachesVerifiesAndServesBinariesReadOnly() throws Exception {
        Path binFile = Files.createTempFile("gcp-bin-", ".tmp");
        try {
            Files.writeString(binFile, "binary-data");
            gcpStorageTypeService.saveCachedBinary("terraform", "1.9.5", "linux", "amd64", binFile, "abc123");
            verify(storage).createFrom(argThat((BlobInfo b) ->
                    "tfbinary/terraform/1.9.5/linux_amd64/terraform".equals(b.getBlobId().getName())), eq(binFile));
            verify(storage).create(argThat((BlobInfo b) ->
                    "tfbinary/terraform/1.9.5/linux_amd64/terraform.sha256".equals(b.getBlobId().getName())), eq("abc123".getBytes(StandardCharsets.UTF_8)));
        } finally {
            Files.deleteIfExists(binFile);
        }

        Blob binBlob = mock(Blob.class);
        Blob sumBlob = mock(Blob.class);
        when(binBlob.exists()).thenReturn(true);
        when(sumBlob.exists()).thenReturn(true);
        when(sumBlob.getContent()).thenReturn("abc123".getBytes(StandardCharsets.UTF_8));
        when(storage.get(BlobId.of(bucketName, "tfbinary/terraform/1.9.5/linux_amd64/terraform"))).thenReturn(binBlob);
        when(storage.get(BlobId.of(bucketName, "tfbinary/terraform/1.9.5/linux_amd64/terraform.sha256"))).thenReturn(sumBlob);

        assertTrue(gcpStorageTypeService.cachedBinaryExists("terraform", "1.9.5", "linux", "amd64"));
        assertEquals(Optional.of("abc123"), gcpStorageTypeService.getCachedBinaryChecksum("terraform", "1.9.5", "linux", "amd64"));

        when(storage.signUrl(any(BlobInfo.class), anyLong(), any(TimeUnit.class), any(Storage.SignUrlOption[].class)))
                .thenReturn(URI.create("https://storage.googleapis.com/bin-signed").toURL());
        assertEquals("https://storage.googleapis.com/bin-signed",
                gcpStorageTypeService.generateBinaryDownloadUrl("terraform", "1.9.5", "linux", "amd64", Duration.ofMinutes(15))
                        .orElseThrow().url());
    }

    @Test
    void writesWriteOnceStateHistoryWithoutTouchingLiveStateAndThrowsConflictOnDuplicate() throws Exception {
        Path stateFile = Files.createTempFile("gcp-state-", ".json");
        try {
            Files.writeString(stateFile, "{\"version\":4}");
            gcpStorageTypeService.saveTerraformStateJsonHistory("org1", "ws1", "hist-1", stateFile, 13L);
            gcpStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-1", stateFile, 13L);

            verify(storage).createFrom(argThat((BlobInfo b) ->
                    "tfstate/org1/ws1/state/hist-1.json".equals(b.getBlobId().getName())),
                    eq(stateFile), eq(Storage.BlobWriteOption.doesNotExist()));
            verify(storage).createFrom(argThat((BlobInfo b) ->
                    "tfstate/org1/ws1/state/hist-1.raw.json".equals(b.getBlobId().getName())),
                    eq(stateFile), eq(Storage.BlobWriteOption.doesNotExist()));
            verify(storage, never()).createFrom(argThat((BlobInfo b) ->
                    b != null && "tfstate/org1/ws1/terraform.tfstate".equals(b.getBlobId().getName())), any(Path.class));

            when(storage.createFrom(argThat((BlobInfo b) ->
                    b != null && "tfstate/org1/ws1/state/hist-dup.raw.json".equals(b.getBlobId().getName())),
                    eq(stateFile), any(Storage.BlobWriteOption[].class)))
                    .thenThrow(new StorageException(412, "Precondition Failed"));

            assertThrows(io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException.class,
                    () -> gcpStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-dup", stateFile, 13L));
        } finally {
            Files.deleteIfExists(stateFile);
        }
    }
}
