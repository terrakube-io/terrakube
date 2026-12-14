package io.terrakube.executor.plugin.tfstate.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.StepOutputPartWriter;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ApiTerraformStateImpl against an in-process stand-in for the API endpoints of the air-gapped executor. */
class ApiTerraformStateImplTest {

    private static final String ORG = "org1";
    private static final String WS = "ws1";
    private static final String JOB = "42";
    private static final String STEP = "step1";
    private static final String SHA = "X-Content-Sha256";

    /** One request the fake API received. */
    record Received(String method, String path, String authorization, String sha256, byte[] body) {
    }

    private HttpServer server;
    private String apiUrl;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Map<String, byte[]> stored = new ConcurrentHashMap<>();
    /** Statuses to answer instead of the normal behaviour, one per request, oldest first. */
    private final Deque<Integer> failures = new ArrayDeque<>();
    /** When set, GETs answer with this SHA-256 instead of the real one. */
    private volatile String wrongSha;
    /** Requests from this one (0-based) on answer 500. */
    private volatile int failFromRequest = Integer.MAX_VALUE;

    @TempDir
    Path work;

    private TerrakubeClient terrakubeClient;
    private WorkspaceSecurity workspaceSecurity;
    private ApiTerraformStateImpl state;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        apiUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        terrakubeClient = mock(TerrakubeClient.class, Answers.RETURNS_DEEP_STUBS);
        workspaceSecurity = mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateServiceToken(anyInt(), any(), anyString(), any())).thenAnswer(invocation ->
                "token-" + invocation.getArgument(0) + "-" + invocation.getArgument(1) + "-"
                        + invocation.getArgument(2) + "-" + invocation.getArgument(3));

        TerraformStatePathService statePathService = new TerraformStatePathService();
        ReflectionTestUtils.setField(statePathService, "apiUrl", apiUrl);
        TerraformOutputPathService outputPathService = new TerraformOutputPathService();
        ReflectionTestUtils.setField(outputPathService, "apiUrl", apiUrl);

        state = ApiTerraformStateImpl.builder()
                .apiUrl(apiUrl + "/")
                .terrakubeClient(terrakubeClient)
                .terraformStatePathService(statePathService)
                .terraformOutputPathService(outputPathService)
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry()))
                .workspaceSecurity(workspaceSecurity)
                .build();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        received.add(new Received(method, path, exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst(SHA), body));
        Integer failure;
        synchronized (failures) {
            failure = failures.poll();
        }
        if (failure == null && received.size() > failFromRequest) {
            failure = 500;
        }
        if (failure != null) {
            respond(exchange, failure, "{\"error\":\"injected\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        switch (method) {
            case "PUT" -> {
                String sha = exchange.getRequestHeaders().getFirst(SHA);
                if (sha == null || !sha.matches("[0-9a-f]{64}")) {
                    respond(exchange, 400, "{\"error\":\"missing-integrity-header\"}".getBytes(StandardCharsets.UTF_8));
                } else if (!sha.equals(DigestUtils.sha256Hex(body))) {
                    respond(exchange, 409, "{\"error\":\"sha256-mismatch\"}".getBytes(StandardCharsets.UTF_8));
                } else {
                    stored.put(path, body);
                    respond(exchange, 201, null);
                }
            }
            case "GET" -> {
                byte[] data = stored.get(path);
                if (data == null) {
                    respond(exchange, 404, null);
                } else {
                    exchange.getResponseHeaders().set(SHA, wrongSha != null ? wrongSha : DigestUtils.sha256Hex(data));
                    respond(exchange, 200, data);
                }
            }
            case "DELETE" -> {
                stored.keySet().removeIf(key -> key.startsWith(path));
                respond(exchange, 204, null);
            }
            default -> respond(exchange, 405, null);
        }
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        if (body == null || body.length == 0) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void failNext(Integer... statuses) {
        synchronized (failures) {
            failures.addAll(List.of(statuses));
        }
    }

    private void recordedPlan(String planUrl) {
        JobAttributes attributes = new JobAttributes();
        attributes.setTerraformPlan(planUrl);
        when(terrakubeClient.getJobById(ORG, JOB).getData().getAttributes()).thenReturn(attributes);
    }

    private void recordedArtifacts(String location, String checksum) {
        JobAttributes attributes = new JobAttributes();
        attributes.setTerraformPlanArtifacts(location);
        attributes.setTerraformPlanArtifactsChecksum(checksum);
        when(terrakubeClient.getJobById(ORG, JOB).getData().getAttributes()).thenReturn(attributes);
    }

    private File file(String name, String content) throws IOException {
        File file = work.resolve(name).toFile();
        Files.writeString(file.toPath(), content);
        return file;
    }

    private String planPath(String job, String step) {
        return "/tfstate/v1/organization/" + ORG + "/workspace/" + WS + "/job/" + job + "/step/" + step + "/plan";
    }

    private static TerraformJob terraformJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId(ORG);
        job.setWorkspaceId(WS);
        job.setJobId(JOB);
        job.setStepId(STEP);
        return job;
    }

    // ---- plan ----

    @Test
    void saveTerraformPlanUploadsThePlanAndItsJsonAndReturnsThePlanUrl() throws IOException {
        file("terraformLibrary.tfPlan", "plan-bytes");
        file("plan.json", "{\"plan\":true}");

        String url = state.saveTerraformPlan(ORG, WS, JOB, STEP, work.toFile());

        assertEquals(apiUrl + planPath(JOB, STEP), url);
        assertEquals(2, received.size());
        Received plan = received.get(0);
        assertEquals("PUT", plan.method());
        assertEquals(planPath(JOB, STEP), plan.path());
        assertEquals("Bearer token-10-org1-42-step1", plan.authorization());
        assertEquals(DigestUtils.sha256Hex("plan-bytes"), plan.sha256());
        assertEquals(planPath(JOB, STEP) + ".json", received.get(1).path());
        assertArrayEquals("{\"plan\":true}".getBytes(StandardCharsets.UTF_8), stored.get(planPath(JOB, STEP) + ".json"));
    }

    @Test
    void saveTerraformPlanReturnsNullWithoutAPlanFile() {
        assertNull(state.saveTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));
        assertTrue(received.isEmpty());
    }

    @Test
    void anUploadIsRetriedOn5xxAnd409ThenSucceeds() throws IOException {
        file("terraformLibrary.tfPlan", "plan-bytes");
        failNext(503, 409);

        String url = state.saveTerraformPlan(ORG, WS, JOB, STEP, work.toFile());

        assertEquals(apiUrl + planPath(JOB, STEP), url);
        assertEquals(3, received.size());
        assertArrayEquals("plan-bytes".getBytes(StandardCharsets.UTF_8), stored.get(planPath(JOB, STEP)));
    }

    @Test
    void anUploadFailsWithAClearMessageAfterThreeAttempts() throws IOException {
        file("terraformLibrary.tfPlan", "plan-bytes");
        failNext(500, 500, 500);

        TerraformStateUnavailableException e = assertThrows(TerraformStateUnavailableException.class,
                () -> state.saveTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals(3, received.size());
        assertTrue(e.getMessage().contains("Terraform plan of job 42 step step1"), e.getMessage());
        assertTrue(e.getMessage().contains("PUT " + apiUrl + planPath(JOB, STEP)), e.getMessage());
        assertTrue(e.getMessage().contains("nothing is treated as stored"), e.getMessage());
        assertTrue(stored.isEmpty());
    }

    @Test
    void anUploadTheApiRefusesIsNotRetried() throws IOException {
        file("terraformLibrary.tfPlan", "plan-bytes");
        failNext(403);

        TerraformStateUnavailableException e = assertThrows(TerraformStateUnavailableException.class,
                () -> state.saveTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals(1, received.size());
        assertTrue(e.getMessage().contains("403"), e.getMessage());
    }

    @Test
    void downloadTerraformPlanVerifiesTheShaAndWritesThePlan() throws IOException {
        stored.put(planPath(JOB, STEP), "plan-bytes".getBytes(StandardCharsets.UTF_8));
        recordedPlan(apiUrl + planPath(JOB, STEP));

        assertTrue(state.downloadTerraformPlan(ORG, WS, JOB, "apply-step", work.toFile()));

        assertEquals("plan-bytes", Files.readString(work.resolve("terraformLibrary.tfPlan")));
        assertEquals("GET", received.get(0).method());
        assertEquals("Bearer token-10-org1-42-apply-step", received.get(0).authorization());
    }

    @Test
    void downloadTerraformPlanReadsAnotherJobsPlanOfTheSameWorkspace() throws IOException {
        // A policy evaluation reads the plan of the job it checks.
        stored.put(planPath("7", "plan-step"), "other-plan".getBytes(StandardCharsets.UTF_8));
        recordedPlan(apiUrl + planPath("7", "plan-step"));

        assertTrue(state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals("other-plan", Files.readString(work.resolve("terraformLibrary.tfPlan")));
    }

    @Test
    void downloadTerraformPlanUsesTheApiForAPlanStoredByAnotherBackend() throws IOException {
        stored.put(planPath(JOB, "plan-step"), "plan-bytes".getBytes(StandardCharsets.UTF_8));
        recordedPlan("https://bucket.s3.amazonaws.com/tfstate/org1/ws1/42/plan-step/terraformLibrary.tfPlan");

        assertTrue(state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals(planPath(JOB, "plan-step"), received.get(0).path());
    }

    @Test
    void downloadTerraformPlanRefusesAPlanOfAnotherWorkspaceWithoutSendingTheToken() {
        recordedPlan("https://evil.example.com/tfstate/v1/organization/org1/workspace/other/job/42/step/s/plan");

        assertThrows(TerraformStateUnavailableException.class,
                () -> state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));
        assertTrue(received.isEmpty());
    }

    @Test
    void downloadTerraformPlanReturnsFalseWhenNoPlanIsRecorded() {
        recordedPlan(null);

        assertFalse(state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));
        assertTrue(received.isEmpty());
    }

    @Test
    void aRecordedPlanMissingFromStorageIsAFailureNotAMissingPlan() {
        recordedPlan(apiUrl + planPath(JOB, STEP));

        assertThrows(TerraformStateUnavailableException.class,
                () -> state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));
        assertEquals(1, received.size());
    }

    @Test
    void aDownloadThatDoesNotMatchItsShaIsRetriedThenFailsAndWritesNothing() {
        stored.put(planPath(JOB, STEP), "plan-bytes".getBytes(StandardCharsets.UTF_8));
        recordedPlan(apiUrl + planPath(JOB, STEP));
        wrongSha = DigestUtils.sha256Hex("something else");

        TerraformStateUnavailableException e = assertThrows(TerraformStateUnavailableException.class,
                () -> state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals(3, received.size());
        assertTrue(e.getMessage().contains("hashed to"), e.getMessage());
        assertFalse(Files.exists(work.resolve("terraformLibrary.tfPlan")));
        try (var leftovers = Files.list(work)) {
            assertEquals(0, leftovers.count(), "no temporary download is left behind");
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void aDownloadIsRetriedOn5xxThenSucceeds() throws IOException {
        stored.put(planPath(JOB, STEP), "plan-bytes".getBytes(StandardCharsets.UTF_8));
        recordedPlan(apiUrl + planPath(JOB, STEP));
        failNext(502);

        assertTrue(state.downloadTerraformPlan(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals(2, received.size());
        assertEquals("plan-bytes", Files.readString(work.resolve("terraformLibrary.tfPlan")));
    }

    @Test
    void downloadTerraformPlanJsonReadsThePlanJson() throws IOException {
        stored.put(planPath(JOB, STEP) + ".json", "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        recordedPlan(apiUrl + planPath(JOB, STEP));

        assertTrue(state.downloadTerraformPlanJson(ORG, WS, JOB, STEP, work.toFile()));

        assertEquals("{\"a\":1}", Files.readString(work.resolve("plan.json")));
        assertEquals(planPath(JOB, STEP) + ".json", received.get(0).path());
    }

    @Test
    void downloadTerraformPlanJsonReturnsFalseWhenTheApiHasNone() {
        recordedPlan(apiUrl + planPath(JOB, STEP));

        assertFalse(state.downloadTerraformPlanJson(ORG, WS, JOB, STEP, work.toFile()));
        assertFalse(Files.exists(work.resolve("plan.json")));
    }

    // ---- artifacts ----

    private String artifactsPath(String step) {
        return "/tfstate/v1/organization/" + ORG + "/workspace/" + WS + "/job/" + JOB + "/step/" + step + "/artifacts";
    }

    @Test
    void saveArtifactsUploadsTheBundleAndReturnsItsUrl() throws IOException {
        String location = state.saveArtifacts(ORG, WS, JOB, STEP, file("bundle.tar.gz", "bundle-bytes"));

        assertEquals(apiUrl + artifactsPath(STEP), location);
        assertEquals(DigestUtils.sha256Hex("bundle-bytes"), received.get(0).sha256());
        assertArrayEquals("bundle-bytes".getBytes(StandardCharsets.UTF_8), stored.get(artifactsPath(STEP)));
    }

    @Test
    void downloadArtifactsWritesTheBundleAndReturnsTheRecordedChecksum() throws IOException {
        stored.put(artifactsPath(STEP), "bundle-bytes".getBytes(StandardCharsets.UTF_8));
        recordedArtifacts(apiUrl + artifactsPath(STEP), "recorded-sha");
        File target = work.resolve("restored.tar.gz").toFile();

        assertEquals("recorded-sha", state.downloadArtifacts(ORG, WS, JOB, target));

        assertEquals("bundle-bytes", Files.readString(target.toPath()));
        assertEquals("Bearer token-10-org1-42-null", received.get(0).authorization());
    }

    @Test
    void downloadArtifactsAcceptsALocationWrittenByAStorageBackend() throws IOException {
        stored.put(artifactsPath(STEP), "bundle-bytes".getBytes(StandardCharsets.UTF_8));
        recordedArtifacts("https://bucket.s3.amazonaws.com/plan-artifacts/org1/ws1/42/step1/plan-artifacts.tar.gz", null);

        assertEquals("", state.downloadArtifacts(ORG, WS, JOB, work.resolve("restored.tar.gz").toFile()));
        assertEquals(artifactsPath(STEP), received.get(0).path());
    }

    @Test
    void downloadArtifactsReturnsNullWhenNoneAreRecorded() {
        recordedArtifacts(null, null);

        assertNull(state.downloadArtifacts(ORG, WS, JOB, work.resolve("restored.tar.gz").toFile()));
        assertTrue(received.isEmpty());
    }

    @Test
    void downloadArtifactsRefusesAnotherJobsBundle() {
        recordedArtifacts(apiUrl + "/tfstate/v1/organization/org1/workspace/ws1/job/7/step/s/artifacts", "sha");

        assertThrows(ArtifactVerificationException.class,
                () -> state.downloadArtifacts(ORG, WS, JOB, work.resolve("restored.tar.gz").toFile()));
        assertTrue(received.isEmpty());
    }

    @Test
    void downloadArtifactsMissingFromStorageIsAVerificationFailure() {
        recordedArtifacts(apiUrl + artifactsPath(STEP), "sha");

        assertThrows(ArtifactVerificationException.class,
                () -> state.downloadArtifacts(ORG, WS, JOB, work.resolve("restored.tar.gz").toFile()));
    }

    @Test
    void deleteArtifactsDeletesTheJobsArtifactsAndSwallowsFailures() {
        state.deleteArtifacts(ORG, WS, JOB);
        assertEquals("DELETE", received.get(0).method());
        assertEquals("/tfstate/v1/organization/org1/workspace/ws1/job/42/artifacts", received.get(0).path());

        failNext(403);
        state.deleteArtifacts(ORG, WS, JOB);
    }

    // ---- state history ----

    @Test
    void saveStateJsonUploadsBothFilesThenCreatesTheHistory() {
        state.saveStateJson(terraformJob(), "{\"json\":1}", "{\"serial\":3,\"lineage\":\"l\"}");

        assertEquals(2, received.size());
        String jsonPath = received.get(0).path();
        assertTrue(jsonPath.matches("/tfstate/v1/organization/org1/workspace/ws1/job/42/history/[0-9a-f-]{36}/state\\.json"), jsonPath);
        String historyId = jsonPath.split("/")[10];
        assertEquals(jsonPath.replace("state.json", "state.raw.json"), received.get(1).path());
        assertEquals(DigestUtils.sha256Hex("{\"json\":1}"), received.get(0).sha256());
        assertEquals("Bearer token-10-org1-42-step1", received.get(0).authorization());

        ArgumentCaptor<HistoryRequest> history = ArgumentCaptor.forClass(HistoryRequest.class);
        verify(terrakubeClient).createHistory(history.capture(), eq(ORG), eq(WS));
        assertEquals(apiUrl + "/tfstate/v1/organization/org1/workspace/ws1/state/" + historyId + ".json",
                history.getValue().getData().getAttributes().getOutput());
        assertEquals(JOB, history.getValue().getData().getAttributes().getJobReference());
        assertEquals("history", history.getValue().getData().getType());
    }

    @Test
    void saveStateJsonCreatesNoHistoryWhenTheRawUploadFails() {
        // The JSON upload succeeds; every attempt of the raw upload fails.
        failFromRequest = 1;

        TerraformStateUnavailableException e = assertThrows(TerraformStateUnavailableException.class,
                () -> state.saveStateJson(terraformJob(), "{\"json\":1}", "{}"));

        assertEquals(4, received.size());
        assertTrue(e.getMessage().contains("raw state of job 42"), e.getMessage());
        verify(terrakubeClient, never()).createHistory(any(), anyString(), anyString());
    }

    @Test
    void saveStateJsonDoesNothingWithoutJson() {
        state.saveStateJson(terraformJob(), null, "{}");

        assertTrue(received.isEmpty());
        verify(terrakubeClient, never()).createHistory(any(), anyString(), anyString());
    }

    // ---- output ----

    private String outputPath() {
        return "/tfoutput/v1/organization/" + ORG + "/job/" + JOB + "/step/" + STEP;
    }

    @Test
    void saveBufferedOutputStreamsTheOutputWithItsErrorAndReturnsTheOutputPath() {
        String result = state.saveBufferedOutput(ORG, JOB, STEP, StepOutputBuffer.ofMessage("hello\n"), "boom");

        assertEquals(apiUrl + outputPath(), result);
        assertEquals("PUT", received.get(0).method());
        assertEquals(outputPath(), received.get(0).path());
        assertEquals("hello\nboom", new String(stored.get(outputPath()), StandardCharsets.UTF_8));
        assertEquals(DigestUtils.sha256Hex("hello\nboom"), received.get(0).sha256());
    }

    @Test
    void saveBufferedOutputUploadsAnEmptyOutput() {
        state.saveBufferedOutput(ORG, JOB, STEP, StepOutputBuffer.ofMessage(""), null);

        assertArrayEquals(new byte[0], stored.get(outputPath()));
        assertEquals(DigestUtils.sha256Hex(new byte[0]), received.get(0).sha256());
    }

    @Test
    void saveOutputPartUploadsThePartAndReturnsTrue() {
        byte[] data = "part-data".getBytes(StandardCharsets.UTF_8);
        StepOutputPartWriter.PartSource source = new StepOutputPartWriter.PartSource() {
            @Override
            public InputStream open() {
                return new ByteArrayInputStream(data);
            }

            @Override
            public long length() {
                return data.length;
            }
        };

        assertTrue(state.saveOutputPart(ORG, JOB, STEP, 3, source));

        assertEquals(outputPath() + "/parts/3", received.get(0).path());
        assertEquals("Bearer token-10-org1-42-step1", received.get(0).authorization());
        assertArrayEquals(data, stored.get(outputPath() + "/parts/3"));
    }

    @Test
    void deleteOutputPartsSendsADeleteAndSwallowsFailures() {
        state.deleteOutputParts(ORG, JOB, STEP);
        assertEquals("DELETE", received.get(0).method());
        assertEquals(outputPath() + "/parts", received.get(0).path());

        failNext(500, 500, 500);
        state.deleteOutputParts(ORG, JOB, STEP);
    }

    // ---- context spool ----

    @Test
    void spoolContextPatchUploadsThePatchAndReturnsTheStorageKey() {
        byte[] gz = {1, 2, 3};

        String key = state.spoolContextPatch(ORG, JOB, STEP, "plan", gz);

        assertEquals("context-spool/org1/42/step1-plan.json.gz", key);
        assertEquals("/context/v1/42/step/step1/spool/plan", received.get(0).path());
        assertArrayEquals(gz, stored.get("/context/v1/42/step/step1/spool/plan"));
    }

    @Test
    void spoolContextPatchReturnsNullWhenTheApiRefusesIt() {
        failNext(400);

        assertNull(state.spoolContextPatch(ORG, JOB, STEP, "plan", new byte[]{1}));
    }

    // ---- binary caches ----

    @Test
    void binaryCachesAreNotKept() {
        File binary = work.resolve("terraform").toFile();
        assertFalse(state.saveTerraformBinary("1.9.0", false, "linux", "amd64", binary));
        assertFalse(state.downloadTerraformBinary("1.9.0", false, "linux", "amd64", binary));
        assertFalse(state.saveOpaBinary("0.68.0", "linux", "amd64", binary));
        assertFalse(state.downloadOpaBinary("0.68.0", "linux", "amd64", binary));
        assertTrue(received.isEmpty());
        verify(workspaceSecurity, never()).generateServiceToken(anyInt(), any(), anyString(), isNull());
    }
}
