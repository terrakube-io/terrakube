package io.terrakube.executor.plugin.tfstate.gcp;

import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.service.mode.TerraformJob;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GcpTerraformStateImplTest {

    private Storage storage;
    private TerrakubeClient terrakubeClient;
    private TerraformOutputPathService terraformOutputPathService;
    private TerraformStatePathService terraformStatePathService;
    private GcpTerraformStateImpl gcpTerraformState;

    private final String bucketName = "test-bucket";
    private final String credentials = Base64.encodeBase64String("{\"test\": \"credentials\"}".getBytes());

    @BeforeEach
    void setUp() {
        storage = mock(Storage.class);
        terrakubeClient = mock(TerrakubeClient.class, Answers.RETURNS_DEEP_STUBS);
        terraformOutputPathService = mock(TerraformOutputPathService.class);
        terraformStatePathService = mock(TerraformStatePathService.class);

        gcpTerraformState = GcpTerraformStateImpl.builder().terraformStateMetadataService(new io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                .bucketName(bucketName)
                .credentials(credentials)
                .storage(storage)
                .terrakubeClient(terrakubeClient)
                .terraformOutputPathService(terraformOutputPathService)
                .terraformStatePathService(terraformStatePathService)
                .storageRetryMetrics(new io.terrakube.executor.plugin.tfstate.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();
    }

    @Test
    void testGetBackendStateFile(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String terraformVersion = "1.5.0";
        File workingDirectory = tempDir.toFile();

        String result = gcpTerraformState.getBackendStateFile(organizationId, workspaceId, workingDirectory, terraformVersion);

        assertEquals("gcp_backend_override.tf", result);
        
        File credentialsFile = new File(workingDirectory, "GCP_CREDENTIALS_FILE.json");
        assertTrue(credentialsFile.exists());
        assertEquals("{\"test\": \"credentials\"}", FileUtils.readFileToString(credentialsFile, Charset.defaultCharset()));

        File backendFile = new File(workingDirectory, "gcp_backend_override.tf");
        assertTrue(backendFile.exists());
        String content = FileUtils.readFileToString(backendFile, Charset.defaultCharset());
        assertTrue(content.contains("bucket      = \"test-bucket\""));
        assertTrue(content.contains("prefix      = \"tfstate/org1/ws1/terraform.tfstate\""));
        assertTrue(content.contains("credentials = \"GCP_CREDENTIALS_FILE.json\""));
    }

    @Test
    void testGetBackendStateFileWithApplicationDefaultCredentials(@TempDir Path tempDir) throws IOException {
        for (String noKey : new String[]{null, "", "   "}) {
            File workingDirectory = Files.createTempDirectory(tempDir, "ws").toFile();
            GcpTerraformStateImpl adcState = GcpTerraformStateImpl.builder().terraformStateMetadataService(new io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                    .bucketName(bucketName)
                    .credentials(noKey)
                    .storage(storage)
                    .terrakubeClient(terrakubeClient)
                    .terraformOutputPathService(terraformOutputPathService)
                    .terraformStatePathService(terraformStatePathService)
                    .storageRetryMetrics(new io.terrakube.executor.plugin.tfstate.StorageRetryMetrics(
                            new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                    .build();

            String result = adcState.getBackendStateFile("org1", "ws1", workingDirectory, "1.5.0");

            assertEquals("gcp_backend_override.tf", result);
            // Without a key the gcs backend uses Application Default Credentials, so no key file is written
            // and the backend block does not point at one.
            assertFalse(new File(workingDirectory, "GCP_CREDENTIALS_FILE.json").exists());
            String content = FileUtils.readFileToString(new File(workingDirectory, "gcp_backend_override.tf"), Charset.defaultCharset());
            assertTrue(content.contains("bucket      = \"test-bucket\""));
            assertTrue(content.contains("prefix      = \"tfstate/org1/ws1/terraform.tfstate\""));
            assertFalse(content.contains("credentials"));
        }
    }

    @Test
    void testSaveTerraformPlan(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();
        File planFile = new File(workingDirectory, "terraformLibrary.tfPlan");
        FileUtils.writeStringToFile(planFile, "plan-content", Charset.defaultCharset());

        String result = gcpTerraformState.saveTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);

        String expectedUrl = "https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan";
        assertEquals(expectedUrl, result);
        verify(storage).create(any(BlobInfo.class), eq("plan-content".getBytes()));
    }

    @Test
    void testSaveTerraformPlanAlsoUploadsPlanJsonWhenPresent(@TempDir Path tempDir) throws IOException {
        File workingDirectory = tempDir.toFile();
        FileUtils.writeStringToFile(new File(workingDirectory, "terraformLibrary.tfPlan"), "plan-content", Charset.defaultCharset());
        FileUtils.writeStringToFile(new File(workingDirectory, "plan.json"), "{\"format_version\":\"1.2\"}", StandardCharsets.UTF_8);

        ArgumentCaptor<BlobInfo> infoCaptor = ArgumentCaptor.forClass(BlobInfo.class);
        String result = gcpTerraformState.saveTerraformPlan("org1", "ws1", "job1", "step1", workingDirectory);

        assertEquals("https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan", result);
        verify(storage, times(2)).create(infoCaptor.capture(), any(byte[].class));
        assertEquals(
                java.util.List.of(
                        BlobId.of("test-bucket", "tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan"),
                        BlobId.of("test-bucket", "tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan.json")),
                infoCaptor.getAllValues().stream().map(BlobInfo::getBlobId).toList());
    }

    @Test
    void testDownloadTerraformPlanJson(@TempDir Path tempDir) throws IOException {
        File workingDirectory = tempDir.toFile();
        when(terrakubeClient.getJobById("org1", "job1").getData().getAttributes().getTerraformPlan())
                .thenReturn("https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan");

        BlobId expectedBlobId = BlobId.of("test-bucket", "tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan.json");
        Blob blob = mock(Blob.class);
        when(storage.get(expectedBlobId)).thenReturn(blob);
        doAnswer(invocation -> {
            FileUtils.writeStringToFile(invocation.<Path>getArgument(0).toFile(), "{\"resource_changes\":[]}", StandardCharsets.UTF_8);
            return null;
        }).when(blob).downloadTo(any(Path.class));

        assertTrue(gcpTerraformState.downloadTerraformPlanJson("org1", "ws1", "job1", "step1", workingDirectory));
        assertEquals("{\"resource_changes\":[]}", FileUtils.readFileToString(new File(workingDirectory, "plan.json"), StandardCharsets.UTF_8));
        verify(storage).get(expectedBlobId);
    }

    @Test
    void testDownloadTerraformPlanJson_ReturnsFalseWhenMissingOrUnset(@TempDir Path tempDir) {
        File workingDirectory = tempDir.toFile();
        when(terrakubeClient.getJobById("org1", "job1").getData().getAttributes().getTerraformPlan())
                .thenReturn(null);
        assertFalse(gcpTerraformState.downloadTerraformPlanJson("org1", "ws1", "job1", "step1", workingDirectory));

        when(terrakubeClient.getJobById("org1", "job1").getData().getAttributes().getTerraformPlan())
                .thenReturn("https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan");
        when(storage.get(any(BlobId.class))).thenReturn(null);
        assertFalse(gcpTerraformState.downloadTerraformPlanJson("org1", "ws1", "job1", "step1", workingDirectory));
    }

    @Test
    void testDownloadTerraformPlanJson_ThrowsOnStorageOutage(@TempDir Path tempDir) {
        File workingDirectory = tempDir.toFile();
        when(terrakubeClient.getJobById("org1", "job1").getData().getAttributes().getTerraformPlan())
                .thenReturn("https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan");
        when(storage.get(any(BlobId.class))).thenThrow(new com.google.cloud.storage.StorageException(503, "Service unavailable"));

        assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> gcpTerraformState.downloadTerraformPlanJson("org1", "ws1", "job1", "step1", workingDirectory));
    }

    // #3671 follow-up: a genuine GCS write failure must retry then throw instead of silently
    // returning null (indistinguishable from "no plan file to save").
    @Test
    void testSaveTerraformPlan_ThrowsAfterRetryingAGenuineFailure(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();
        File planFile = new File(workingDirectory, "terraformLibrary.tfPlan");
        FileUtils.writeStringToFile(planFile, "plan-content", Charset.defaultCharset());

        when(storage.create(any(BlobInfo.class), any(byte[].class)))
                .thenThrow(new com.google.cloud.storage.StorageException(503, "Service unavailable"));

        assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> gcpTerraformState.saveTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory));

        verify(storage, times(3)).create(any(BlobInfo.class), any(byte[].class));
    }

    @Test
    void testDownloadTerraformPlan(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();

        String planUrl = "https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan";
        when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                .thenReturn(planUrl);

        BlobId expectedBlobId = BlobId.of("test-bucket", "tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan");
        Blob blob = mock(Blob.class);
        when(storage.get(expectedBlobId)).thenReturn(blob);
        doAnswer(invocation -> {
            FileUtils.writeStringToFile(invocation.<Path>getArgument(0).toFile(), "source-content", Charset.defaultCharset());
            return null;
        }).when(blob).downloadTo(any(Path.class));

        boolean result = gcpTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);

        assertTrue(result);
        File downloadedPlan = new File(workingDirectory, "terraformLibrary.tfPlan");
        assertEquals("source-content", FileUtils.readFileToString(downloadedPlan, Charset.defaultCharset()));

        verify(storage).get(expectedBlobId);
        verify(blob).downloadTo(downloadedPlan.toPath());
    }

    // #3671 follow-up: a genuine download failure must retry then throw instead of silently
    // leaving planGcExist false with no clear signal why.
    @Test
    void testDownloadTerraformPlan_ThrowsAfterRetryingAGenuineFailure(@TempDir Path tempDir) {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();

        String planUrl = "https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan";
        when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                .thenReturn(planUrl);

        Blob blob = mock(Blob.class);
        when(storage.get(any(BlobId.class))).thenReturn(blob);
        doThrow(new com.google.cloud.storage.StorageException(503, "Service unavailable"))
                .when(blob).downloadTo(any(Path.class));

        assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> gcpTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory));

        verify(storage, times(3)).get(any(BlobId.class));
        verify(blob, times(3)).downloadTo(any(Path.class));
    }

    @Test
    void testDownloadTerraformPlan_ThrowsAfterRetryingWhenBlobMissing(@TempDir Path tempDir) {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();

        String planUrl = "https://storage.cloud.google.com/test-bucket/tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan";
        when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                .thenReturn(planUrl);

        when(storage.get(any(BlobId.class))).thenReturn(null);

        io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException thrown = assertThrows(
                io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> gcpTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory));

        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertTrue(thrown.getCause().getMessage().contains("Terraform plan not found"));
        verify(storage, times(3)).get(any(BlobId.class));
    }

    @Test
    void testSaveStateJson() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org1");
        job.setWorkspaceId("ws1");
        job.setJobId("job1");

        String applyJSON = "{\"state\": \"applied\"}";
        String rawState = "{\"state\": \"raw\"}";

        when(terraformStatePathService.getStateJsonPath(anyString(), anyString(), anyString())).thenReturn("https://api/state.json");

        gcpTerraformState.saveStateJson(job, applyJSON, rawState);

        verify(storage, times(2)).create(any(BlobInfo.class), any(byte[].class));
        verify(terrakubeClient).createHistory(any(HistoryRequest.class), eq("org1"), eq("ws1"));
    }

    @Test
    void testSaveBufferedOutputStreamsToStorage() throws Exception {
        when(terraformOutputPathService.getOutputPath("org1", "job1", "step1")).thenReturn("https://api/output");
        java.io.ByteArrayOutputStream uploaded = new java.io.ByteArrayOutputStream();
        when(storage.createFrom(any(BlobInfo.class), any(java.io.InputStream.class))).thenAnswer(invocation -> {
            invocation.<java.io.InputStream>getArgument(1).transferTo(uploaded);
            return null;
        });

        try (StepOutputBuffer buffer = new StepOutputBuffer(4, null)) {
            buffer.appendln("output-content");
            String result = gcpTerraformState.saveBufferedOutput("org1", "job1", "step1", buffer, "error-content");

            assertEquals("https://api/output", result);
        }
        assertEquals("output-content\nerror-content", uploaded.toString(StandardCharsets.UTF_8));
    }

    @Test
    void testSaveOutputPartGoesUnderThePartsFolderOfTheStep() throws Exception {
        java.io.ByteArrayOutputStream uploaded = new java.io.ByteArrayOutputStream();
        ArgumentCaptor<BlobInfo> info = ArgumentCaptor.forClass(BlobInfo.class);
        when(storage.createFrom(info.capture(), any(java.io.InputStream.class))).thenAnswer(invocation -> {
            invocation.<java.io.InputStream>getArgument(1).transferTo(uploaded);
            return null;
        });

        assertTrue(gcpTerraformState.saveOutputPart("org1", "job1", "step1", 12, PART_SOURCE));

        assertEquals("tfoutput/org1/job1/step1.parts/000012.part", info.getValue().getBlobId().getName());
        assertEquals("part-content", uploaded.toString(StandardCharsets.UTF_8));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testDeleteOutputPartsRemovesOnlyThePartsOfTheStep() {
        com.google.cloud.storage.Blob first = mock(com.google.cloud.storage.Blob.class);
        com.google.cloud.storage.Blob second = mock(com.google.cloud.storage.Blob.class);
        BlobId firstId = BlobId.of(bucketName, "tfoutput/org1/job1/step1.parts/000001.part");
        BlobId secondId = BlobId.of(bucketName, "tfoutput/org1/job1/step1.parts/000002.part");
        when(first.getBlobId()).thenReturn(firstId);
        when(second.getBlobId()).thenReturn(secondId);
        com.google.api.gax.paging.Page<com.google.cloud.storage.Blob> page = mock(com.google.api.gax.paging.Page.class);
        when(page.iterateAll()).thenReturn(java.util.List.of(first, second));
        when(storage.list(eq(bucketName), any(com.google.cloud.storage.Storage.BlobListOption[].class))).thenReturn(page);

        gcpTerraformState.deleteOutputParts("org1", "job1", "step1");

        verify(storage).delete(java.util.List.of(firstId, secondId));
    }

    @Test
    void testDeleteOutputPartsDoesNotThrowWhenStorageFails() {
        when(storage.list(eq(bucketName), any(com.google.cloud.storage.Storage.BlobListOption[].class))).thenThrow(new RuntimeException("down"));

        assertDoesNotThrow(() -> gcpTerraformState.deleteOutputParts("org1", "job1", "step1"));
    }

    private static final io.terrakube.executor.service.logs.StepOutputPartWriter.PartSource PART_SOURCE = new io.terrakube.executor.service.logs.StepOutputPartWriter.PartSource() {
            public java.io.InputStream open() {
                return new java.io.ByteArrayInputStream("part-content".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            public long length() {
                return 12;
            }
        };

    @Test
    void testSpoolContextPatch() {
        String organizationId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String phase = "plan";
        byte[] gzippedPatch = "dummy-gzipped-bytes".getBytes(StandardCharsets.UTF_8);

        String result = gcpTerraformState.spoolContextPatch(organizationId, jobId, stepId, phase, gzippedPatch);

        assertEquals("context-spool/org1/job1/step1-plan.json.gz", result);
        verify(storage).create(
                argThat((BlobInfo info) -> info != null
                        && info.getBlobId().getName().equals("context-spool/org1/job1/step1-plan.json.gz")
                        && "application/gzip".equals(info.getContentType())
                        && info.getContentEncoding() == null),
                eq(gzippedPatch));
    }

    // ----- plan artifacts

    private static final String ARTIFACT_OBJECT = "plan-artifacts/org1/ws1/job1/step1/plan-artifacts.tar.gz";

    private io.terrakube.client.model.organization.job.JobAttributes recordedArtifacts(String location, String checksum) {
        io.terrakube.client.model.organization.job.JobAttributes attributes = new io.terrakube.client.model.organization.job.JobAttributes();
        attributes.setTerraformPlanArtifacts(location);
        attributes.setTerraformPlanArtifactsChecksum(checksum);
        when(terrakubeClient.getJobById("org1", "job1").getData().getAttributes()).thenReturn(attributes);
        return attributes;
    }

    @Test
    void savingArtifactsStreamsTheBundleToItsOwnPrefix(@TempDir Path tempDir) throws Exception {
        File bundle = new File(tempDir.toFile(), "bundle.tar.gz");
        FileUtils.writeStringToFile(bundle, "tar-gz-bytes", Charset.defaultCharset());

        String location = gcpTerraformState.saveArtifacts("org1", "ws1", "job1", "step1", bundle);

        assertEquals("https://storage.cloud.google.com/" + bucketName + "/" + ARTIFACT_OBJECT, location);
        org.mockito.ArgumentCaptor<BlobInfo> info = org.mockito.ArgumentCaptor.forClass(BlobInfo.class);
        verify(storage).createFrom(info.capture(), eq(bundle.toPath()));
        assertEquals(bucketName, info.getValue().getBucket());
        assertEquals(ARTIFACT_OBJECT, info.getValue().getName());
    }

    @Test
    void savingArtifactsRetriesATransientFailure(@TempDir Path tempDir) throws Exception {
        File bundle = new File(tempDir.toFile(), "bundle.tar.gz");
        FileUtils.writeStringToFile(bundle, "x", Charset.defaultCharset());
        when(storage.createFrom(any(BlobInfo.class), any(Path.class)))
                .thenThrow(new RuntimeException("503"))
                .thenReturn(mock(com.google.cloud.storage.Blob.class));

        assertDoesNotThrow(() -> gcpTerraformState.saveArtifacts("org1", "ws1", "job1", "step1", bundle));

        verify(storage, times(2)).createFrom(any(BlobInfo.class), any(Path.class));
    }

    @Test
    void downloadingArtifactsWritesTheBundleAndReturnsTheRecordedChecksum(@TempDir Path tempDir) throws Exception {
        recordedArtifacts("https://storage.cloud.google.com/" + bucketName + "/" + ARTIFACT_OBJECT, "abc123");
        com.google.cloud.storage.Blob blob = mock(com.google.cloud.storage.Blob.class);
        when(storage.get(BlobId.of(bucketName, ARTIFACT_OBJECT))).thenReturn(blob);
        File target = new File(tempDir.toFile(), "downloaded.tar.gz");
        doAnswer(invocation -> {
            FileUtils.writeStringToFile(((Path) invocation.getArgument(0)).toFile(), "bundle-bytes", Charset.defaultCharset());
            return null;
        }).when(blob).downloadTo(any(Path.class));

        assertEquals("abc123", gcpTerraformState.downloadArtifacts("org1", "ws1", "job1", target));

        assertEquals("bundle-bytes", FileUtils.readFileToString(target, Charset.defaultCharset()));
    }

    @Test
    void aJobWithoutArtifactsHasNothingToDownload(@TempDir Path tempDir) {
        recordedArtifacts(null, null);

        assertNull(gcpTerraformState.downloadArtifacts("org1", "ws1", "job1", new File(tempDir.toFile(), "x")));

        verifyNoInteractions(storage);
    }

    @Test
    void aRecordedLocationInAnotherJobOrTenantIsRefusedWithoutTouchingTheBucket(@TempDir Path tempDir) {
        recordedArtifacts("https://storage.cloud.google.com/" + bucketName + "/plan-artifacts/other-org/ws1/job1/step1/plan-artifacts.tar.gz", "abc");

        assertThrows(io.terrakube.executor.plugin.tfstate.ArtifactVerificationException.class,
                () -> gcpTerraformState.downloadArtifacts("org1", "ws1", "job1", new File(tempDir.toFile(), "x")));
        verifyNoInteractions(storage);
    }

    @Test
    void anObjectMissingFromTheBucketIsReportedAsMissingNotAsAnOutage(@TempDir Path tempDir) {
        recordedArtifacts("https://storage.cloud.google.com/" + bucketName + "/" + ARTIFACT_OBJECT, "abc123");
        when(storage.get(any(BlobId.class))).thenReturn(null);

        io.terrakube.executor.plugin.tfstate.ArtifactVerificationException thrown = assertThrows(
                io.terrakube.executor.plugin.tfstate.ArtifactVerificationException.class,
                () -> gcpTerraformState.downloadArtifacts("org1", "ws1", "job1", new File(tempDir.toFile(), "x")));
        assertTrue(thrown.getMessage().contains("missing"));
    }

    @Test
    void anOutageWhileDownloadingIsNotMistakenForNoArtifacts(@TempDir Path tempDir) {
        recordedArtifacts("https://storage.cloud.google.com/" + bucketName + "/" + ARTIFACT_OBJECT, "abc123");
        when(storage.get(any(BlobId.class))).thenThrow(new RuntimeException("503"));

        assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> gcpTerraformState.downloadArtifacts("org1", "ws1", "job1", new File(tempDir.toFile(), "x")));
    }

    @Test
    void deletingArtifactsRemovesTheRecordedObjectAndNeverFailsTheCaller() {
        recordedArtifacts("https://storage.cloud.google.com/" + bucketName + "/" + ARTIFACT_OBJECT, "abc123");

        gcpTerraformState.deleteArtifacts("org1", "ws1", "job1");

        verify(storage).delete(BlobId.of(bucketName, ARTIFACT_OBJECT));

        when(storage.delete(any(BlobId.class))).thenThrow(new RuntimeException("denied"));
        assertDoesNotThrow(() -> gcpTerraformState.deleteArtifacts("org1", "ws1", "job1"));
    }

    @Test
    void testSaveTerraformBinaryKeysTheBlobByOsAndArchitecture(@TempDir Path tempDir) throws IOException {
        File binary = tempDir.resolve("tofu").toFile();
        FileUtils.writeStringToFile(binary, "tofu-binary", Charset.defaultCharset());
        ArgumentCaptor<BlobInfo> info = ArgumentCaptor.forClass(BlobInfo.class);

        assertTrue(gcpTerraformState.saveTerraformBinary("v1.12.6", true, "linux", "arm64", binary));

        verify(storage).createFrom(info.capture(), eq(binary.toPath()));
        assertEquals(BlobId.of(bucketName, "tfbinary/tofu/v1.12.6/linux_arm64/tofu"), info.getValue().getBlobId());
    }

    @Test
    void testDownloadTerraformBinaryReadsTheBlobOfItsOwnOsAndArchitecture(@TempDir Path tempDir) throws IOException {
        BlobId blobId = BlobId.of(bucketName, "tfbinary/terraform/1.9.0/linux_amd64/terraform");
        com.google.cloud.storage.Blob blob = mock(com.google.cloud.storage.Blob.class);
        when(blob.exists()).thenReturn(true);
        when(storage.get(blobId)).thenReturn(blob);
        doAnswer(invocation -> {
            Path dest = invocation.getArgument(1);
            Files.writeString(dest, "terraform-binary", StandardCharsets.UTF_8);
            return null;
        }).when(storage).downloadTo(eq(blobId), any(Path.class));
        File target = tempDir.resolve("terraform/1.9.0/terraform").toFile();

        assertTrue(gcpTerraformState.downloadTerraformBinary("1.9.0", false, "linux", "amd64", target));
        assertEquals("terraform-binary", FileUtils.readFileToString(target, StandardCharsets.UTF_8));

        // Nothing is cached for another architecture, so it is never handed this binary.
        assertFalse(gcpTerraformState.downloadTerraformBinary("1.9.0", false, "linux", "arm64", target));
    }

    @Test
    void testSaveAndDownloadInfracostSha256Checksum() {
        BlobId checksumId = BlobId.of(bucketName, "infracost/0.10.50/linux_amd64/infracost.sha256");
        String sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        assertTrue(gcpTerraformState.saveInfracostChecksum("0.10.50", "linux", "amd64", sha256));

        ArgumentCaptor<BlobInfo> info = ArgumentCaptor.forClass(BlobInfo.class);
        verify(storage).create(info.capture(), eq(sha256.getBytes(StandardCharsets.UTF_8)));
        assertEquals(checksumId, info.getValue().getBlobId());

        com.google.cloud.storage.Blob blob = mock(com.google.cloud.storage.Blob.class);
        when(blob.exists()).thenReturn(true);
        when(storage.get(checksumId)).thenReturn(blob);
        when(storage.readAllBytes(checksumId)).thenReturn(sha256.getBytes(StandardCharsets.UTF_8));

        assertEquals(sha256, gcpTerraformState.downloadInfracostChecksum("0.10.50", "linux", "amd64").orElseThrow());
    }
}
