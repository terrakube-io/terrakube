package io.terrakube.executor.plugin.tfstate.local;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.service.mode.TerraformJob;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LocalTerraformStateImplTest {

    // The tests below write under ~/.terraform-spring-boot and delete it recursively. A private
    // user.home keeps them away from the directory api and registry tests use in parallel builds.
    @TempDir
    Path home;

    private String originalHome;
    private TerrakubeClient terrakubeClient;
    private TerraformOutputPathService terraformOutputPathService;
    private TerraformStatePathService terraformStatePathService;
    private LocalTerraformStateImpl localTerraformState;

    @BeforeEach
    void setUp() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        terrakubeClient = mock(TerrakubeClient.class, Answers.RETURNS_DEEP_STUBS);
        terraformOutputPathService = mock(TerraformOutputPathService.class);
        terraformStatePathService = mock(TerraformStatePathService.class);

        localTerraformState = LocalTerraformStateImpl.builder().terraformStateMetadataService(new io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                .terrakubeClient(terrakubeClient)
                .terraformOutputPathService(terraformOutputPathService)
                .terraformStatePathService(terraformStatePathService)
                .sharedStorage(true)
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

        String result = localTerraformState.getBackendStateFile(organizationId, workspaceId, workingDirectory, terraformVersion);

        assertEquals("terrakube_override.tf", result);
        File backendFile = new File(workingDirectory, "terrakube_override.tf");
        assertTrue(backendFile.exists());
        
        String content = FileUtils.readFileToString(backendFile, Charset.defaultCharset());
        assertTrue(content.contains("backend \"local\""));
        
        String expectedPath = FileUtils.getUserDirectoryPath().concat(
                FilenameUtils.separatorsToSystem(
                        String.format("/.terraform-spring-boot/local/backend/%s/%s/terraform.tfstate", organizationId, workspaceId)));
        assertTrue(content.contains("path                  = \"" + expectedPath + "\""));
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

        String result = localTerraformState.saveTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);

        assertNotNull(result);
        assertTrue(result.contains(".terraform-spring-boot/local/state/org1/ws1/job1/step1/terraformLibrary.tfPlan"));
        
        File savedPlan = new File(result);
        assertTrue(savedPlan.exists());
        assertEquals("plan-content", FileUtils.readFileToString(savedPlan, Charset.defaultCharset()));
        
        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    @Test
    void testSaveAndDownloadTerraformPlanJsonLocalAndHttp(@TempDir Path tempDir) throws IOException {
        File workingDirectory = tempDir.resolve("plan-work").toFile();
        assertTrue(workingDirectory.mkdirs());
        FileUtils.writeStringToFile(new File(workingDirectory, "terraformLibrary.tfPlan"), "plan-content", Charset.defaultCharset());
        FileUtils.writeStringToFile(new File(workingDirectory, "plan.json"), "{\"resource_changes\":[]}", Charset.defaultCharset());

        try {
            String savedPlanPath = localTerraformState.saveTerraformPlan("org1", "ws1", "job-json", "step1", workingDirectory);
            assertNotNull(savedPlanPath);
            assertTrue(new File(savedPlanPath + ".json").exists());

            when(terrakubeClient.getJobById("org1", "job-json").getData().getAttributes().getTerraformPlan())
                    .thenReturn(savedPlanPath);

            File evalWorkDir = tempDir.resolve("eval-work").toFile();
            assertTrue(evalWorkDir.mkdirs());
            assertTrue(localTerraformState.downloadTerraformPlanJson("org1", "ws1", "job-json", "step1", evalWorkDir));
            assertEquals("{\"resource_changes\":[]}", FileUtils.readFileToString(new File(evalWorkDir, "plan.json"), Charset.defaultCharset()));

            // Missing .json returns false cleanly
            assertTrue(new File(savedPlanPath + ".json").delete());
            File missingWorkDir = tempDir.resolve("missing-work").toFile();
            assertTrue(missingWorkDir.mkdirs());
            assertFalse(localTerraformState.downloadTerraformPlanJson("org1", "ws1", "job-json", "step1", missingWorkDir));

            // Null recorded plan returns false cleanly
            when(terrakubeClient.getJobById("org1", "job-json").getData().getAttributes().getTerraformPlan())
                    .thenReturn(null);
            assertFalse(localTerraformState.downloadTerraformPlanJson("org1", "ws1", "job-json", "step1", missingWorkDir));
        } finally {
            FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
        }

        // HTTP download happy path + 404 path
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
        java.util.concurrent.atomic.AtomicReference<String> authHeader = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/plan.tfstate.json", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "{\"http_plan\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/missing.tfstate.json", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            io.terrakube.executor.service.workspace.security.WorkspaceSecurity workspaceSecurity =
                    mock(io.terrakube.executor.service.workspace.security.WorkspaceSecurity.class);
            when(workspaceSecurity.generateAccessToken(60, "org1", "ws1", "job-http", "step1")).thenReturn("jwt-token");
            localTerraformState.setWorkspaceSecurity(workspaceSecurity);

            File httpWorkDir = tempDir.resolve("http-work").toFile();
            assertTrue(httpWorkDir.mkdirs());
            when(terrakubeClient.getJobById("org1", "job-http").getData().getAttributes().getTerraformPlan())
                    .thenReturn("http://localhost:" + port + "/plan.tfstate");
            assertTrue(localTerraformState.downloadTerraformPlanJson("org1", "ws1", "job-http", "step1", httpWorkDir));
            assertEquals("Bearer jwt-token", authHeader.get());
            assertEquals("{\"http_plan\":true}", FileUtils.readFileToString(new File(httpWorkDir, "plan.json"), Charset.defaultCharset()));

            when(terrakubeClient.getJobById("org1", "job-http").getData().getAttributes().getTerraformPlan())
                    .thenReturn("http://localhost:" + port + "/missing.tfstate");
            assertFalse(localTerraformState.downloadTerraformPlanJson("org1", "ws1", "job-http", "step1", httpWorkDir));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testDownloadTerraformPlan(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();
        
        File remotePlanDir = new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot/test/local/plan");
        remotePlanDir.mkdirs();
        File remotePlanFile = new File(remotePlanDir, "terraformLibrary.tfPlan");
        FileUtils.writeStringToFile(remotePlanFile, "remote-plan-content", Charset.defaultCharset());

        when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                .thenReturn(remotePlanFile.getAbsolutePath());

        boolean result = localTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);

        assertTrue(result);
        File downloadedPlan = new File(workingDirectory, "terraformLibrary.tfPlan");
        assertTrue(downloadedPlan.exists());
        assertEquals("remote-plan-content", FileUtils.readFileToString(downloadedPlan, Charset.defaultCharset()));
        
        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    // #3671 follow-up: a genuine copy failure must retry then throw instead of silently leaving
    // planExists false with no clear signal why.
    @Test
    void testDownloadTerraformPlan_ThrowsAfterRetryingAGenuineFailure(@TempDir Path tempDir) {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();

        File nonexistentSource = new File(tempDir.toFile(), "does-not-exist/terraformLibrary.tfPlan");
        when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                .thenReturn(nonexistentSource.getAbsolutePath());

        assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                () -> localTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory));
    }

    @Test
    void testDownloadTerraformPlanHttpWithAuth(@TempDir Path tempDir) throws IOException {
        String organizationId = "org1";
        String workspaceId = "ws1";
        String jobId = "job1";
        String stepId = "step1";
        File workingDirectory = tempDir.toFile();

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
        java.util.concurrent.atomic.AtomicReference<String> authHeader = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/plan.tfstate", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "http-plan-content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String httpPlanUrl = "http://localhost:" + port + "/plan.tfstate";

            io.terrakube.executor.service.workspace.security.WorkspaceSecurity workspaceSecurity = mock(io.terrakube.executor.service.workspace.security.WorkspaceSecurity.class);
            when(workspaceSecurity.generateAccessToken(60, organizationId, workspaceId, jobId, stepId)).thenReturn("mock-token-xyz");

            localTerraformState.setWorkspaceSecurity(workspaceSecurity);

            when(terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan())
                    .thenReturn(httpPlanUrl);

            boolean result = localTerraformState.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);

            assertTrue(result);
            assertEquals("Bearer mock-token-xyz", authHeader.get());
            File downloadedPlan = new File(workingDirectory, "terraformLibrary.tfPlan");
            assertTrue(downloadedPlan.exists());
            assertEquals("http-plan-content", FileUtils.readFileToString(downloadedPlan, Charset.defaultCharset()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testSaveStateJson() throws IOException {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org1");
        job.setWorkspaceId("ws1");
        job.setJobId("job1");

        String applyJSON = "{\"state\": \"applied\"}";
        String rawState = "{\"state\": \"raw\"}";

        when(terraformStatePathService.getStateJsonPath(anyString(), anyString(), anyString())).thenReturn("http://api/state.json");

        localTerraformState.saveStateJson(job, applyJSON, rawState);

        verify(terrakubeClient).createHistory(any(HistoryRequest.class), eq("org1"), eq("ws1"));
        
        // We can't easily know the UUID generated, but we know where it should be saved.
        // It's in ~/.terraform-spring-boot/local/state/org1/ws1/state/
        File stateDir = new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot/local/state/org1/ws1/state/");
        assertTrue(stateDir.exists() && stateDir.isDirectory());
        File[] files = stateDir.listFiles();
        assertNotNull(files);
        assertTrue(files.length >= 2); // One .json and one .raw.json
        
        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    @Test
    void testSaveOutput() throws IOException {
        String organizationId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String output = "output-content";
        String outputError = "error-content";

        when(terraformOutputPathService.getOutputPath(organizationId, jobId, stepId)).thenReturn("http://api/output");

        String result = localTerraformState.saveBufferedOutput(organizationId, jobId, stepId, StepOutputBuffer.ofMessage(output), outputError);

        assertEquals("http://api/output", result);
        
        String expectedOutputPath = FileUtils.getUserDirectoryPath().concat(
                FilenameUtils.separatorsToSystem(
                        String.format("/.terraform-spring-boot/local/output/%s/%s/%s.tfoutput", organizationId, jobId, stepId)));
        File outputFile = new File(expectedOutputPath);
        assertTrue(outputFile.exists());
        assertEquals("output-contenterror-content", FileUtils.readFileToString(outputFile, Charset.defaultCharset()));
        
        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    // #3671 follow-up: a genuine write failure must retry then throw instead of silently
    // returning a success-looking output path with nothing actually written.
    @Test
    void testSaveOutput_ThrowsAfterRetryingAGenuineFailure() throws IOException {
        String organizationId = "org-save-output-fail-test";
        String jobId = "job-save-output-fail-test";
        String stepId = "step-save-output-fail-test";

        // Pre-create a plain file where the implementation needs to create a directory, so
        // FileUtils.writeStringToFile's own mkdirs() fails reliably with a genuine IOException.
        File blockingFile = new File(FileUtils.getUserDirectoryPath(),
                String.format(".terraform-spring-boot/local/output/%s/%s", organizationId, jobId));
        FileUtils.forceMkdirParent(blockingFile);
        FileUtils.writeStringToFile(blockingFile, "blocking", Charset.defaultCharset());

        try {
            assertThrows(io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException.class,
                    () -> localTerraformState.saveBufferedOutput(organizationId, jobId, stepId, StepOutputBuffer.ofMessage("output"), "error"));
        } finally {
            FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(),
                    String.format(".terraform-spring-boot/local/output/%s", organizationId)));
        }
    }

    @Test
    void testSaveAndDownloadOpaBinary(@TempDir Path tempDir) throws IOException {
        String version = "0.68.0";
        String os = "linux";
        String arch = "amd64";

        File sourceFile = tempDir.resolve("opa_mock").toFile();
        FileUtils.writeStringToFile(sourceFile, "mock-opa-binary-data", Charset.defaultCharset());

        boolean saved = localTerraformState.saveOpaBinary(version, os, arch, sourceFile);
        assertTrue(saved);

        File targetFile = tempDir.resolve("opa_restored").toFile();
        boolean downloaded = localTerraformState.downloadOpaBinary(version, os, arch, targetFile);
        assertTrue(downloaded);
        assertTrue(targetFile.exists());
        assertEquals("mock-opa-binary-data", FileUtils.readFileToString(targetFile, Charset.defaultCharset()));

        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    @Test
    void testSaveAndDownloadInfracostBinaryAndChecksum(@TempDir Path tempDir) throws IOException {
        String version = "0.10.50-test";
        String os = "linux";
        String arch = "amd64";
        String sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        File sourceFile = tempDir.resolve("infracost_mock").toFile();
        FileUtils.writeStringToFile(sourceFile, "mock-infracost-binary-data", Charset.defaultCharset());

        assertTrue(localTerraformState.saveInfracostBinary(version, os, arch, sourceFile));
        assertTrue(localTerraformState.saveInfracostChecksum(version, os, arch, sha256));

        File sidecarFile = new File(FileUtils.getUserDirectoryPath(),
                ".terraform-spring-boot/local/infracost/" + version + "/" + os + "_" + arch + "/infracost.sha256");
        assertTrue(sidecarFile.exists());
        assertEquals(sha256, FileUtils.readFileToString(sidecarFile, Charset.defaultCharset()));

        File targetFile = tempDir.resolve("infracost_restored").toFile();
        assertTrue(localTerraformState.downloadInfracostBinary(version, os, arch, targetFile));
        assertEquals("mock-infracost-binary-data", FileUtils.readFileToString(targetFile, Charset.defaultCharset()));
        assertEquals(sha256, localTerraformState.downloadInfracostChecksum(version, os, arch).orElseThrow());

        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(),
                ".terraform-spring-boot/local/infracost/" + version));
    }

    @Test
    void testTerraformBinaryIsOnlyRestoredOnTheOsAndArchitectureItWasCachedFrom(@TempDir Path tempDir) throws IOException {
        // A version no real job uses, so only this test's own cache directory is created and removed.
        String version = "0.0.0-binary-cache-test";
        File cacheDirectory = new File(FileUtils.getUserDirectoryPath(),
                ".terraform-spring-boot/local/binary/terraform/" + version);
        try {
            File sourceFile = tempDir.resolve("terraform").toFile();
            FileUtils.writeStringToFile(sourceFile, "amd64-terraform-binary", Charset.defaultCharset());

            assertTrue(localTerraformState.saveTerraformBinary(version, false, "linux", "amd64", sourceFile));

            File targetFile = tempDir.resolve("restored/terraform").toFile();
            assertFalse(localTerraformState.downloadTerraformBinary(version, false, "linux", "arm64", targetFile));
            assertFalse(targetFile.exists());

            assertTrue(localTerraformState.downloadTerraformBinary(version, false, "linux", "amd64", targetFile));
            assertEquals("amd64-terraform-binary", FileUtils.readFileToString(targetFile, Charset.defaultCharset()));
        } finally {
            FileUtils.deleteQuietly(cacheDirectory);
        }
    }

    @Test
    void testSaveBufferedOutputWritesTheWholeOutput() throws IOException {
        when(terraformOutputPathService.getOutputPath("org1", "job1", "step1")).thenReturn("http://api/output");

        try (io.terrakube.executor.service.logs.StepOutputBuffer buffer = new io.terrakube.executor.service.logs.StepOutputBuffer(4, null)) {
            buffer.appendln("output-content");
            String result = localTerraformState.saveBufferedOutput("org1", "job1", "step1", buffer, "error-content");

            assertEquals("http://api/output", result);
        }
        File outputFile = new File(FileUtils.getUserDirectoryPath().concat(
                FilenameUtils.separatorsToSystem("/.terraform-spring-boot/local/output/org1/job1/step1.tfoutput")));
        try {
            assertEquals("output-content\nerror-content", FileUtils.readFileToString(outputFile, java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
        }
    }

    @Test
    void testSaveOutputPartsAreWrittenNextToTheFinalOutputAndDeleted() throws Exception {
        File stepFolder = new File(FileUtils.getUserDirectoryPath().concat(
                FilenameUtils.separatorsToSystem("/.terraform-spring-boot/local/output/orgParts/jobParts/stepParts.parts")));
        for (int number : new int[]{1, 2}) {
            byte[] bytes = ("part " + number).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(localTerraformState.saveOutputPart("orgParts", "jobParts", "stepParts", number,
                    new io.terrakube.executor.service.logs.StepOutputPartWriter.PartSource() {
                        public java.io.InputStream open() {
                            return new java.io.ByteArrayInputStream(bytes);
                        }

                        public long length() {
                            return bytes.length;
                        }
                    }));
        }
        assertEquals("part 1", FileUtils.readFileToString(new File(stepFolder, "000001.part"), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("part 2", FileUtils.readFileToString(new File(stepFolder, "000002.part"), java.nio.charset.StandardCharsets.UTF_8));

        localTerraformState.deleteOutputParts("orgParts", "jobParts", "stepParts");

        assertFalse(stepFolder.exists());
    }

    @AfterEach
    void removeOutputPartsOfTheTest() {
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath().concat(
                FilenameUtils.separatorsToSystem("/.terraform-spring-boot/local/output/orgParts"))));
        System.setProperty("user.home", originalHome);
    }

    @Test
    void testSpoolContextPatch() throws IOException {
        String organizationId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String phase = "plan";
        byte[] gzippedPatch = "dummy-gzipped-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        String result = localTerraformState.spoolContextPatch(organizationId, jobId, stepId, phase, gzippedPatch);

        assertNotNull(result);
        assertTrue(result.contains(".terraform-spring-boot/local/context-spool/org1/job1/step1-plan.json.gz"));

        File spooledFile = new File(FileUtils.getUserDirectoryPath(), result);
        assertTrue(spooledFile.exists());
        assertArrayEquals(gzippedPatch, FileUtils.readFileToByteArray(spooledFile));

        // Cleanup
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot"));
    }

    @Test
    void testSpoolContextPatchPathTraversalRejected() {
        String result = localTerraformState.spoolContextPatch("../../etc", "job1", "step1", "plan", "data".getBytes());
        assertNull(result);
    }

    @Test
    void testSpoolContextPatchReturnsNullWhenNoSharedPath() {
        LocalTerraformStateImpl unsharedState = LocalTerraformStateImpl.builder().terraformStateMetadataService(new io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                .terrakubeClient(terrakubeClient)
                .terraformOutputPathService(terraformOutputPathService)
                .terraformStatePathService(terraformStatePathService)
                .sharedStorage(false)
                .sharedDirectory(null)
                .storageRetryMetrics(new io.terrakube.executor.plugin.tfstate.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();
        String result = unsharedState.spoolContextPatch("org1", "job1", "step1", "plan", "data".getBytes());
        assertNull(result);
    }
}

