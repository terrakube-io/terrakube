package io.terrakube.executor.plugin.tfstate.api;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.internal.PresignedUrlResponse;
import io.terrakube.client.model.organization.job.Job;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.client.model.organization.job.step.Step;
import io.terrakube.client.model.response.ResponseWithInclude;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.azure.AzureTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.aws.AwsTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.configuration.TerraformStateAutoConfiguration;
import io.terrakube.executor.plugin.tfstate.configuration.TerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.configuration.TerraformStateType;
import io.terrakube.executor.plugin.tfstate.gcp.GcpTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.http.HttpTerraformStateImpl;
import io.terrakube.executor.service.common.ApiBinaryCacheClient;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApiTerraformStateImplTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private String baseUrl;
    private TerrakubeClient terrakubeClient;
    private ExecutorTokenManager tokenManager;
    private TerraformStatePathService statePathService;
    private TerraformOutputPathService outputPathService;
    private ApiBinaryCacheClient apiBinaryCacheClient;
    private ApiTerraformStateImpl apiState;

    private final Map<String, byte[]> serverStore = new ConcurrentHashMap<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            if ("PUT".equalsIgnoreCase(method)) {
                serverStore.put(path, ex.getRequestBody().readAllBytes());
                ex.sendResponseHeaders(204, -1);
            } else if ("GET".equalsIgnoreCase(method)) {
                byte[] data = serverStore.get(path);
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.sendResponseHeaders(200, data.length);
                    ex.getResponseBody().write(data);
                }
            } else if ("DELETE".equalsIgnoreCase(method)) {
                serverStore.remove(path);
                ex.sendResponseHeaders(204, -1);
            } else {
                ex.sendResponseHeaders(405, -1);
            }
            ex.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        terrakubeClient = mock(TerrakubeClient.class);
        tokenManager = mock(ExecutorTokenManager.class);
        when(tokenManager.getExecutorServiceToken(anyString(), anyString(), any())).thenReturn("svc-jwt");
        when(tokenManager.getActiveExecutorServiceToken()).thenReturn("svc-jwt");

        statePathService = new TerraformStatePathService();
        ReflectionTestUtils.setField(statePathService, "apiUrl", baseUrl);
        outputPathService = new TerraformOutputPathService();
        ReflectionTestUtils.setField(outputPathService, "apiUrl", baseUrl);
        apiBinaryCacheClient = mock(ApiBinaryCacheClient.class);
        when(apiBinaryCacheClient.isEnabled()).thenReturn(true);

        apiState = ApiTerraformStateImpl.builder()
                .terrakubeClient(terrakubeClient)
                .terraformStatePathService(statePathService)
                .terraformOutputPathService(outputPathService)
                .terraformStateMetadataService(new TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry()))
                .executorTokenManager(tokenManager)
                .apiBinaryCacheClient(apiBinaryCacheClient)
                .apiBaseUrl(baseUrl)
                .build();
    }

    @AfterEach
    void tearDown() {
        JobContextHolder.clear();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void savesAndDownloadsPlanAndPlanJsonAcrossSteps() throws Exception {
        String orgId = UUID.randomUUID().toString();
        String wsId = UUID.randomUUID().toString();
        String planStepId = UUID.randomUUID().toString();
        String applyStepId = UUID.randomUUID().toString();
        String jobId = "42";

        Path planDir = tempDir.resolve("plan-wd");
        Files.createDirectories(planDir);
        Files.writeString(planDir.resolve("terraformLibrary.tfPlan"), "binary-plan-bytes");
        Files.writeString(planDir.resolve("plan.json"), "{\"format\":\"1.2\"}");

        String planUrl = apiState.saveTerraformPlan(orgId, wsId, jobId, planStepId, planDir.toFile());
        assertEquals(baseUrl + "/tfstate/v1/organization/" + orgId + "/workspace/" + wsId
                + "/jobId/42/step/" + planStepId + "/terraform.tfstate", planUrl);
        assertEquals("Bearer svc-jwt", lastAuth.get());

        Job job = new Job();
        JobAttributes attrs = new JobAttributes();
        attrs.setTerraformPlan(planUrl);
        job.setAttributes(attrs);
        ResponseWithInclude<Job, Step> jobResp = new ResponseWithInclude<>();
        jobResp.setData(job);
        when(terrakubeClient.getJobById(orgId, jobId)).thenReturn(jobResp);

        Path applyDir = tempDir.resolve("apply-wd");
        Files.createDirectories(applyDir);
        assertTrue(apiState.downloadTerraformPlan(orgId, wsId, jobId, applyStepId, applyDir.toFile()));
        assertTrue(apiState.downloadTerraformPlanJson(orgId, wsId, jobId, applyStepId, applyDir.toFile()));

        assertEquals("binary-plan-bytes", Files.readString(applyDir.resolve("terraformLibrary.tfPlan")));
        assertEquals("{\"format\":\"1.2\"}", Files.readString(applyDir.resolve("plan.json")));
    }

    @Test
    void bootstrapUploadNeverRequestsAWriteUrl() throws Exception {
        ReflectionTestUtils.setField(apiState, "bootstrapAuthEnabled", true);
        var file = Files.writeString(tempDir.resolve("bundle"), "payload");
        apiState.saveArtifacts("org", "ws", "42", UUID.randomUUID().toString(), file.toFile());
        verifyNoInteractions(terrakubeClient);
        assertEquals("Bearer svc-jwt", lastAuth.get());
        assertArrayEquals(Files.readAllBytes(file),
                serverStore.get("/api/v1/internal/storage/organization/org/workspace/ws/job/42/artifacts/content"));
    }

    @Test
    void savesDownloadsAndDeletesArtifactsWithPresignedAndStreamingFallback() throws Exception {
        String orgId = UUID.randomUUID().toString();
        String wsId = UUID.randomUUID().toString();
        String stepId = UUID.randomUUID().toString();
        String jobId = "42";

        File bundle = tempDir.resolve("bundle.tar.gz").toFile();
        Files.writeString(bundle.toPath(), "gzip-bundle");

        // Presigned upload
        PresignedUrlResponse uploadPresigned = new PresignedUrlResponse();
        uploadPresigned.setUrl(baseUrl + "/presigned-put");
        uploadPresigned.setHeaders(Map.of("x-custom", "1", "Host", "ignored"));
        uploadPresigned.setFallbackApiPath("/api/v1/internal/storage/organization/" + orgId + "/workspace/" + wsId + "/job/42/artifacts/content");
        when(terrakubeClient.requestArtifactUploadUrl(orgId, wsId, jobId)).thenReturn(uploadPresigned);

        String savedLoc = apiState.saveArtifacts(orgId, wsId, jobId, stepId, bundle);
        assertEquals(baseUrl + "/api/v1/internal/storage/plan-artifacts/" + orgId + "/" + wsId + "/42/" + stepId + "/plan-artifacts.tar.gz", savedLoc);
        assertArrayEquals("gzip-bundle".getBytes(StandardCharsets.UTF_8), serverStore.get("/presigned-put"));

        // Presigned fails -> falls back to API content stream with Bearer token
        Job job = new Job();
        JobAttributes attrs = new JobAttributes();
        attrs.setTerraformPlanArtifacts(savedLoc);
        attrs.setTerraformPlanArtifactsChecksum("deadbeef");
        job.setAttributes(attrs);
        ResponseWithInclude<Job, Step> jobResp = new ResponseWithInclude<>();
        jobResp.setData(job);
        when(terrakubeClient.getJobById(orgId, jobId)).thenReturn(jobResp);

        String contentPath = "/api/v1/internal/storage/organization/" + orgId + "/workspace/" + wsId + "/job/42/artifacts/content";
        serverStore.put(contentPath, "fallback-bundle".getBytes(StandardCharsets.UTF_8));
        PresignedUrlResponse downloadPresigned = new PresignedUrlResponse();
        downloadPresigned.setUrl(baseUrl + "/missing-presigned");
        downloadPresigned.setFallbackApiPath(contentPath);
        when(terrakubeClient.requestArtifactDownloadUrl(orgId, wsId, jobId)).thenReturn(downloadPresigned);

        File restored = tempDir.resolve("restored.tar.gz").toFile();
        String checksum = apiState.downloadArtifacts(orgId, wsId, jobId, restored);
        assertEquals("deadbeef", checksum);
        assertEquals("fallback-bundle", Files.readString(restored.toPath()));

        apiState.deleteArtifacts(orgId, wsId, jobId);
        verify(terrakubeClient).deleteJobArtifacts(orgId, wsId, jobId);
    }

    @Test
    void uploadsStateJsonOutputPartsAndRespectsReadOnlyBinariesAndAutoConfiguration() throws Exception {
        String orgId = UUID.randomUUID().toString();
        String wsId = UUID.randomUUID().toString();
        String stepId = UUID.randomUUID().toString();
        TerraformJob tfJob = new TerraformJob();
        tfJob.setOrganizationId(orgId);
        tfJob.setWorkspaceId(wsId);
        tfJob.setJobId("42");
        tfJob.setStepId(stepId);

        apiState.saveStateJson(tfJob, "{\"values\":{}}", "{\"version\":4,\"serial\":3}");
        ArgumentCaptor<HistoryRequest> historyCaptor = ArgumentCaptor.forClass(HistoryRequest.class);
        verify(terrakubeClient).createHistory(historyCaptor.capture(), eq(orgId), eq(wsId));
        verify(tokenManager, atLeastOnce()).getExecutorServiceToken(orgId, "42", stepId);
        assertTrue(historyCaptor.getValue().getData().getAttributes().getOutput().contains("/tfstate/v1/organization/" + orgId));
        assertTrue(serverStore.keySet().stream().anyMatch(k -> k.endsWith(".json")));
        assertTrue(serverStore.keySet().stream().anyMatch(k -> k.endsWith(".raw.json")));

        // Blank rawState must NOT upload a .raw.json snapshot
        serverStore.clear();
        apiState.saveStateJson(tfJob, "{\"values\":{}}", "   ");
        assertTrue(serverStore.keySet().stream().anyMatch(k -> k.endsWith(".json") && !k.endsWith(".raw.json")));
        assertFalse(serverStore.keySet().stream().anyMatch(k -> k.endsWith(".raw.json")));

        // Output & parts
        StepOutputBuffer buffer = new StepOutputBuffer();
        buffer.append("line 1\n");
        String outputUrl = apiState.saveBufferedOutput(orgId, "42", stepId, buffer, "err\n");
        assertEquals(baseUrl + "/tfoutput/v1/organization/" + orgId + "/job/42/step/" + stepId, outputUrl);
        assertEquals("line 1\nerr\n", new String(
                serverStore.get("/api/v1/internal/storage/organization/" + orgId + "/job/42/step/" + stepId + "/output"),
                StandardCharsets.UTF_8));

        assertTrue(apiState.saveOutputPart(orgId, "42", stepId, 1, new io.terrakube.executor.service.logs.StepOutputPartWriter.PartSource() {
            @Override public java.io.InputStream open() { return new ByteArrayInputStream("part1".getBytes(StandardCharsets.UTF_8)); }
            @Override public long length() { return 5; }
        }));
        assertNotNull(serverStore.get("/api/v1/internal/storage/organization/" + orgId + "/job/42/step/" + stepId + "/output-parts/1"));
        apiState.deleteOutputParts(orgId, "42", stepId);

        // Strictly read-only binaries & no-op spoolContextPatch
        assertFalse(apiState.saveTerraformBinary("1.9.5", false, "linux", "amd64", tempDir.toFile()));
        assertFalse(apiState.saveOpaBinary("1.0.0", "linux", "amd64", tempDir.toFile()));
        assertFalse(apiState.saveInfracostBinary("0.10.50", "linux", "amd64", tempDir.toFile()));
        assertFalse(apiState.saveInfracostChecksum("0.10.50", "linux", "amd64", "abc"));
        assertNull(apiState.spoolContextPatch(orgId, "42", stepId, "plan", new byte[] {1, 2}));

        when(apiBinaryCacheClient.downloadVerifiedBinary(eq("terraform"), eq("1.9.5"), eq("linux"), eq("amd64"), any(File.class), any(Instant.class)))
                .thenReturn(Optional.of(new ApiBinaryCacheClient.DownloadedBinary(tempDir.toFile(), "sha")));
        assertTrue(apiState.downloadTerraformBinary("1.9.5", false, "linux", "amd64", tempDir.toFile()));

        // AutoConfiguration wraps ApiTerraformStateImpl in HttpTerraformStateImpl with zero cloud credentials
        TerraformStateAutoConfiguration config = new TerraformStateAutoConfiguration();
        TerraformStateProperties props = new TerraformStateProperties();
        props.setType(TerraformStateType.ApiTerraformStateImpl);
        TerraformState configured = config.terraformState(
                terrakubeClient, props,
                new AzureTerraformStateProperties(), new AwsTerraformStateProperties(), new GcpTerraformStateProperties(),
                statePathService, outputPathService, new TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()),
                new StorageRetryMetrics(new SimpleMeterRegistry()), mock(WorkspaceSecurity.class));
        HttpTerraformStateImpl httpWrapper = assertInstanceOf(HttpTerraformStateImpl.class, configured);
        assertInstanceOf(ApiTerraformStateImpl.class, httpWrapper.getDelegate());
    }

    @Test
    void supportsNonBootstrapWorkspaceSecurityCrossJobDriftPlanAndStreamingContextFlag() throws Exception {
        String orgId = UUID.randomUUID().toString();
        String wsId = UUID.randomUUID().toString();
        String driftPlanStepId = UUID.randomUUID().toString();
        String currentStepId = UUID.randomUUID().toString();

        WorkspaceSecurity workspaceSecurity = mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateServiceToken(eq(15), eq(orgId), eq("42"), any()))
                .thenReturn("ws-sec-jwt");
        ExecutorTokenManager failingBootstrapManager = mock(ExecutorTokenManager.class);
        when(failingBootstrapManager.getExecutorServiceToken(any(), any(), any()))
                .thenThrow(new IllegalStateException("bootstrap token must not be used when disabled"));

        ApiTerraformStateImpl nonBootstrapState = ApiTerraformStateImpl.builder()
                .terrakubeClient(terrakubeClient)
                .terraformStatePathService(statePathService)
                .terraformOutputPathService(outputPathService)
                .terraformStateMetadataService(new TerraformStateMetadataService(new com.fasterxml.jackson.databind.ObjectMapper()))
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry()))
                .workspaceSecurity(workspaceSecurity)
                .executorTokenManager(failingBootstrapManager)
                .bootstrapAuthEnabled(false)
                .apiBinaryCacheClient(apiBinaryCacheClient)
                .apiBaseUrl(baseUrl)
                .build();

        // Cross-job referenced plan for headless OPA drift evaluation
        Job job = new Job();
        JobAttributes attrs = new JobAttributes();
        attrs.setTerraformPlan(baseUrl + "/tfstate/v1/organization/" + orgId
                + "/workspace/" + wsId + "/jobId/10/step/" + driftPlanStepId + "/terraform.tfstate");
        attrs.setTerraformPlanArtifacts(baseUrl + "/api/v1/internal/storage/plan-artifacts/"
                + orgId + "/" + wsId + "/42/" + currentStepId + "/plan-artifacts.tar.gz");
        attrs.setTerraformPlanArtifactsChecksum("chk-1");
        job.setAttributes(attrs);
        ResponseWithInclude<Job, Step> jobResp = new ResponseWithInclude<>();
        jobResp.setData(job);
        when(terrakubeClient.getJobById(orgId, "42")).thenReturn(jobResp);

        String crossJobPath = "/api/v1/internal/storage/organization/" + orgId
                + "/workspace/" + wsId + "/job/10/step/" + driftPlanStepId + "/plan-json";
        serverStore.put(crossJobPath, "{\"drift\":true}".getBytes(StandardCharsets.UTF_8));

        Path wd = tempDir.resolve("drift-wd");
        Files.createDirectories(wd);
        assertTrue(nonBootstrapState.downloadTerraformPlanJson(orgId, wsId, "42", currentStepId, wd.toFile()));
        assertEquals("{\"drift\":true}", Files.readString(wd.resolve("plan.json")));
        assertEquals("Bearer ws-sec-jwt", lastAuth.get());
        verifyNoInteractions(failingBootstrapManager);

        // JobContextHolder.useApiStorageStreaming bypasses presigned URL
        TerraformJob tfJob = new TerraformJob();
        tfJob.setOrganizationId(orgId);
        tfJob.setWorkspaceId(wsId);
        tfJob.setJobId("42");
        tfJob.setStepId(currentStepId);
        tfJob.setUseApiStorageStreaming(true);
        JobContextHolder.set(tfJob);

        String contentPath = "/api/v1/internal/storage/organization/" + orgId + "/workspace/" + wsId + "/job/42/artifacts/content";
        PresignedUrlResponse uploadPresigned = new PresignedUrlResponse();
        uploadPresigned.setUrl(baseUrl + "/presigned-never-called");
        uploadPresigned.setFallbackApiPath(contentPath);
        when(terrakubeClient.requestArtifactUploadUrl(orgId, wsId, "42")).thenReturn(uploadPresigned);

        File bundle = tempDir.resolve("stream-bundle.tar.gz").toFile();
        Files.writeString(bundle.toPath(), "streamed-gz");
        nonBootstrapState.saveArtifacts(orgId, wsId, "42", currentStepId, bundle);
        assertNull(serverStore.get("/presigned-never-called"));
        assertArrayEquals("streamed-gz".getBytes(StandardCharsets.UTF_8), serverStore.get(contentPath));
    }

    @Test
    void doesNotFollowRedirectsOnAuthenticatedApiRequests() throws Exception {
        String orgId = UUID.randomUUID().toString();
        String wsId = UUID.randomUUID().toString();
        String stepId = UUID.randomUUID().toString();
        AtomicReference<String> leakedAuth = new AtomicReference<>();

        server.createContext("/redirect-leak-target", ex -> {
            leakedAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.createContext("/api/v1/internal/storage/organization/" + orgId + "/job/42/step/" + stepId + "/output", ex -> {
            ex.getResponseHeaders().add("Location", baseUrl + "/redirect-leak-target");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        StepOutputBuffer buffer = new StepOutputBuffer();
        buffer.append("line\n");
        assertThrows(RuntimeException.class,
                () -> apiState.saveBufferedOutput(orgId, "42", stepId, buffer, ""));
        assertNull(leakedAuth.get(), "Authenticated API requests must not follow 302 redirects");
    }
}
