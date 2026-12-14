package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.workspace.history.History;
import io.terrakube.client.model.organization.workspace.history.HistoryAttributes;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.executor.plugin.tfstate.ArtifactStorageKeys;
import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadata;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.StepOutputPartWriter;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.input.BoundedInputStream;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps everything {@code LocalTerraformStateImpl} writes to disk (plans, plan JSON, state history, plan
 * artifacts, step output and its parts, context spool) in the API's storage instead, over HTTPS, for an
 * executor that reaches the Terrakube API and nothing else (no object storage, no Redis). Live state goes
 * through the HTTP backend of {@code HttpTerraformStateImpl}, which uses this class as its delegate.
 *
 * <p>Every request carries the executor's own token for the job ({@link WorkspaceSecurity#generateServiceToken}),
 * every upload its SHA-256 in {@value #SHA256_HEADER} (the API refuses a body that does not match it before
 * storing anything), and every download is checked against the SHA-256 the API sends back. IO errors, 5xx
 * and 409 are retried ({@link StorageRetryMetrics}: 3 attempts with backoff), then reported as a
 * {@link TerraformStateUnavailableException}. Binary caches are not kept: those methods keep the interface's
 * defaults, so binaries are downloaded as usual.
 */
@Slf4j
@Builder
@Getter
@Setter
public class ApiTerraformStateImpl implements TerraformState {

    public static final String SHA256_HEADER = "X-Content-Sha256";

    private static final String BACKEND = "api";
    private static final String TERRAFORM_PLAN_FILE = "terraformLibrary.tfPlan";
    private static final String TERRAFORM_PLAN_JSON_FILE = "plan.json";
    private static final String CONTEXT_SPOOL_LOCATION = "context-spool/%s/%s/%s-%s.json.gz";
    private static final int MAX_ERROR_DETAIL = 300;

    private static final String SAFE_STEP = "[A-Za-z0-9._-]+";
    // A plan recorded by this backend: <api>/tfstate/v1/organization/<org>/workspace/<ws>/job/<job>/step/<step>/plan
    private static final Pattern API_PLAN = Pattern.compile(
            "/tfstate/v1/organization/([^/]+)/workspace/([^/]+)/job/(\\d+)/step/(" + SAFE_STEP + ")/plan$");
    // A plan recorded by an executor that writes the storage itself (bucket URL or local path):
    // .../<org>/<ws>/<job>/<step>/terraformLibrary.tfPlan
    private static final Pattern STORED_PLAN = Pattern.compile(
            "/([^/]+)/([^/]+)/(\\d+)/(" + SAFE_STEP + ")/" + Pattern.quote(TERRAFORM_PLAN_FILE) + "$");
    private static final Pattern API_ARTIFACTS = Pattern.compile(
            "/tfstate/v1/organization/([^/]+)/workspace/([^/]+)/job/(\\d+)/step/(" + SAFE_STEP + ")/artifacts$");

    /** {@code io.terrakube.api.url}: every request goes there, whatever URL a job record holds. */
    @NonNull
    private String apiUrl;

    @NonNull
    private TerrakubeClient terrakubeClient;

    @NonNull
    private TerraformStatePathService terraformStatePathService;

    @NonNull
    private TerraformOutputPathService terraformOutputPathService;

    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    @NonNull
    private WorkspaceSecurity workspaceSecurity;

    @Builder.Default
    private TerraformStateMetadataService terraformStateMetadataService = new TerraformStateMetadataService(null);

    /** Lifetime of the token minted for each attempt of each request. */
    @Builder.Default
    private int tokenTtlMinutes = 10;

    @Builder.Default
    private Duration connectTimeout = Duration.ofSeconds(10);

    /** How long a request may take until the API answers (the upload of the body included). */
    @Builder.Default
    private Duration requestTimeout = Duration.ofMinutes(10);

    @Builder.Default
    private HttpClient httpClient = null;

    @Override
    public String getBackendStateFile(String organizationId, String workspaceId, File workingDirectory, String terraformVersion) {
        // HttpTerraformStateImpl writes the backend; this class only ever runs as its delegate.
        throw new UnsupportedOperationException("ApiTerraformStateImpl keeps live state through the HTTP backend: "
                + "use it as the delegate of HttpTerraformStateImpl (TerraformStateType=ApiTerraformStateImpl)");
    }

    // ---- plan -------------------------------------------------------------------------------------------

    @Override
    public String saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        File tfPlan = new File(workingDirectory, TERRAFORM_PLAN_FILE);
        log.info("terraformStateFile Path: {} {}", tfPlan.getAbsolutePath(), tfPlan.exists());
        if (!tfPlan.exists()) {
            return null;
        }
        String planUrl = planUrl(organizationId, workspaceId, jobId, stepId);
        put("plan-write", "the Terraform plan of job " + jobId + " step " + stepId, planUrl,
                fileBody(tfPlan), organizationId, jobId, stepId);

        File tfPlanJson = new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE);
        if (tfPlanJson.exists()) {
            put("plan-json-write", "the Terraform plan JSON of job " + jobId + " step " + stepId, planUrl + ".json",
                    fileBody(tfPlanJson), organizationId, jobId, stepId);
        }
        log.info("Terraform plan of job {} step {} saved through the API: {}", jobId, stepId, planUrl);
        return planUrl;
    }

    @Override
    public boolean downloadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        String recorded = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan();
        if (recorded == null || recorded.isBlank()) {
            return false;
        }
        String planUrl = recordedPlanUrl(recorded, organizationId, workspaceId, jobId);
        log.info("Downloading the Terraform plan of job {} from {}", jobId, planUrl);
        // The caller only asks when a plan is recorded, so a missing one is a failure, not "no plan" (#3671).
        boolean found = get("plan-read", "the Terraform plan of job " + jobId, planUrl,
                new File(workingDirectory, TERRAFORM_PLAN_FILE), organizationId, jobId, stepId);
        if (!found) {
            throw new TerraformStateUnavailableException("The Terraform plan recorded on job " + jobId
                    + " is not in the API's storage (GET " + planUrl + " answered 404)", null);
        }
        return true;
    }

    @Override
    public boolean downloadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        String recorded = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan();
        if (recorded == null || recorded.isBlank()) {
            return false;
        }
        String planJsonUrl = recordedPlanUrl(recorded, organizationId, workspaceId, jobId) + ".json";
        log.info("Downloading the Terraform plan JSON of job {} from {}", jobId, planJsonUrl);
        boolean found = get("plan-json-read", "the Terraform plan JSON of job " + jobId, planJsonUrl,
                new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE), organizationId, jobId, stepId);
        if (!found) {
            log.warn("Terraform plan JSON {} not found", planJsonUrl);
        }
        return found;
    }

    /**
     * The URL to read a recorded plan from, rebuilt on {@link #apiUrl} from the ids the record holds. The
     * plan may be another job's of the same workspace (a policy evaluation reads the plan it checks), never
     * another workspace's, and the token is never sent to a host the record names.
     */
    private String recordedPlanUrl(String recorded, String organizationId, String workspaceId, String jobId) {
        String path = pathOf(recorded);
        for (Pattern pattern : new Pattern[]{API_PLAN, STORED_PLAN}) {
            Matcher matcher = pattern.matcher(path);
            if (matcher.find() && organizationId.equals(matcher.group(1)) && workspaceId.equals(matcher.group(2))
                    && isSafeStep(matcher.group(4))) {
                return planUrl(organizationId, workspaceId, matcher.group(3), matcher.group(4));
            }
        }
        throw new TerraformStateUnavailableException("The Terraform plan recorded on job " + jobId + " (" + recorded
                + ") is not a plan of workspace " + workspaceId + ", so it was not downloaded", null);
    }

    // ---- plan artifacts ----------------------------------------------------------------------------------

    @Override
    public String saveArtifacts(String organizationId, String workspaceId, String jobId, String stepId, File bundle) {
        String url = artifactsUrl(organizationId, workspaceId, jobId, stepId);
        put("artifacts-write", "the plan artifacts of job " + jobId + " step " + stepId, url,
                fileBody(bundle), organizationId, jobId, stepId);
        log.info("Plan artifacts of job {} step {} saved through the API: {}", jobId, stepId, url);
        return url;
    }

    @Override
    public String downloadArtifacts(String organizationId, String workspaceId, String jobId, File target)
            throws ArtifactVerificationException {
        JobAttributes attributes = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes();
        String location = attributes.getTerraformPlanArtifacts();
        if (location == null || location.isBlank()) {
            return null;
        }
        String url = artifactsUrl(organizationId, workspaceId, jobId, artifactsStep(location, organizationId, workspaceId, jobId));
        log.info("Downloading the plan artifacts of job {} from {}", jobId, url);
        boolean found = get("artifacts-read", "the plan artifacts of job " + jobId, url, target, organizationId, jobId, null);
        if (!found) {
            throw new ArtifactVerificationException("The plan artifacts bundle of job " + jobId
                    + " is missing from the API's storage (GET " + url + " answered 404)");
        }
        return attributes.getTerraformPlanArtifactsChecksum() == null ? "" : attributes.getTerraformPlanArtifactsChecksum();
    }

    /** The step of a recorded artifacts location, which must be this job's: written by this backend or by one that writes the storage itself. */
    private String artifactsStep(String location, String organizationId, String workspaceId, String jobId)
            throws ArtifactVerificationException {
        Matcher matcher = API_ARTIFACTS.matcher(pathOf(location));
        if (matcher.find()) {
            if (organizationId.equals(matcher.group(1)) && workspaceId.equals(matcher.group(2))
                    && jobId.equals(matcher.group(3)) && isSafeStep(matcher.group(4))) {
                return matcher.group(4);
            }
            throw new ArtifactVerificationException("The recorded plan artifacts location is not this job's artifacts bundle: " + location);
        }
        // plan-artifacts/<org>/<ws>/<job>/<step>/plan-artifacts.tar.gz; throws when it is not this job's.
        return ArtifactStorageKeys.keyFromLocation(location, organizationId, workspaceId, jobId).split("/")[4];
    }

    @Override
    public void deleteArtifacts(String organizationId, String workspaceId, String jobId) {
        String url = String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/artifacts", base(), organizationId, workspaceId, jobId);
        try {
            delete("artifacts-delete", "the plan artifacts of job " + jobId, url, organizationId, jobId, null);
        } catch (RuntimeException e) {
            // The storage's lifecycle rule for plan-artifacts/ is the backstop.
            log.warn("Could not delete the plan artifacts of job {}: {}", jobId, e.getMessage());
        }
    }

    // ---- state history -----------------------------------------------------------------------------------

    @Override
    public void saveStateJson(TerraformJob terraformJob, String applyJSON, String rawState) {
        if (applyJSON == null) {
            return;
        }
        String organizationId = terraformJob.getOrganizationId();
        String workspaceId = terraformJob.getWorkspaceId();
        String jobId = terraformJob.getJobId();
        String stepId = terraformJob.getStepId();
        String historyId = UUID.randomUUID().toString();
        String historyBase = String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/history/%s",
                base(), organizationId, workspaceId, jobId, historyId);

        put("state-write", "the state JSON of job " + jobId + " (history " + historyId + ")", historyBase + "/state.json",
                bytesBody(applyJSON.getBytes(StandardCharsets.UTF_8)), organizationId, jobId, stepId);
        put("state-write", "the raw state of job " + jobId + " (history " + historyId + ")", historyBase + "/state.raw.json",
                bytesBody((rawState == null ? "" : rawState).getBytes(StandardCharsets.UTF_8)), organizationId, jobId, stepId);

        // Only once both files are stored, so a failed upload never leaves a history row pointing at nothing.
        HistoryAttributes historyAttributes = new HistoryAttributes();
        TerraformStateMetadata metadata = terraformStateMetadataService.extractMetadata(rawState);
        historyAttributes.setOutput(terraformStatePathService.getStateJsonPath(organizationId, workspaceId, historyId));
        historyAttributes.setSerial(metadata.getSerial());
        historyAttributes.setMd5(metadata.getMd5());
        historyAttributes.setLineage(metadata.getLineage());
        historyAttributes.setJobReference(jobId);
        History newHistory = new History();
        newHistory.setType("history");
        newHistory.setAttributes(historyAttributes);
        HistoryRequest historyRequest = new HistoryRequest();
        historyRequest.setData(newHistory);

        terrakubeClient.createHistory(historyRequest, organizationId, workspaceId);
    }

    // ---- step output -------------------------------------------------------------------------------------

    @Override
    public String saveBufferedOutput(String organizationId, String jobId, String stepId, StepOutputBuffer output, String outputError) {
        String url = outputUrl(organizationId, jobId, stepId);
        // Snapshot the buffer first: every attempt must send the exact bytes that were hashed.
        Path snapshot = null;
        try {
            snapshot = Files.createTempFile("terrakube-output-", ".log");
            try (InputStream in = output.openStream(outputError)) {
                Files.copy(in, snapshot, StandardCopyOption.REPLACE_EXISTING);
            }
            Path source = snapshot;
            put("output-write", "the output of job " + jobId + " step " + stepId, url,
                    body(() -> Files.newInputStream(source)), organizationId, jobId, stepId);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not snapshot the output of job " + jobId + " step " + stepId, e);
        } finally {
            if (snapshot != null) {
                try {
                    Files.deleteIfExists(snapshot);
                } catch (IOException e) {
                    log.warn("Could not delete {}: {}", snapshot, e.getMessage());
                }
            }
        }
        log.info("Output of job {} step {} saved through the API", jobId, stepId);
        return terraformOutputPathService.getOutputPath(organizationId, jobId, stepId);
    }

    @Override
    public boolean saveOutputPart(String organizationId, String jobId, String stepId, int partNumber, StepOutputPartWriter.PartSource data) {
        put("output-part-write", "output part " + partNumber + " of job " + jobId + " step " + stepId,
                outputUrl(organizationId, jobId, stepId) + "/parts/" + partNumber,
                body(data::open), organizationId, jobId, stepId);
        return true;
    }

    @Override
    public void deleteOutputParts(String organizationId, String jobId, String stepId) {
        try {
            delete("output-parts-delete", "the output parts of job " + jobId + " step " + stepId,
                    outputUrl(organizationId, jobId, stepId) + "/parts", organizationId, jobId, stepId);
        } catch (RuntimeException e) {
            // Removed with the rest of the job's output when the workspace data is deleted.
            log.warn("Could not delete the output parts of step {}: {}", stepId, e.getMessage());
        }
    }

    // ---- context spool -----------------------------------------------------------------------------------

    @Override
    public String spoolContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data) {
        String url = String.format("%s/context/v1/%s/step/%s/spool/%s", base(), jobId, stepId, phase);
        try {
            put("spool-write", "the " + phase + " context spool of job " + jobId + " step " + stepId, url,
                    bytesBody(data), organizationId, jobId, stepId);
            log.info("Successfully spooled context patch for job {} step {} phase {} through the API", jobId, stepId, phase);
            return String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        } catch (RuntimeException e) {
            log.warn("Failed to spool context patch for job {} step {} phase {} through the API: {}", jobId, stepId, phase, e.getMessage());
            return null;
        }
    }

    // ---- HTTP --------------------------------------------------------------------------------------------

    /** A request body that can be read again for each attempt. */
    @FunctionalInterface
    private interface BodySource {
        InputStream open() throws IOException;
    }

    /** A body with its length and SHA-256, worked out by reading it once before the upload. */
    private record Body(BodySource source, long length, String sha256) {
    }

    private static Body fileBody(File file) {
        Path path = file.toPath();
        return body(() -> Files.newInputStream(path));
    }

    private static Body bytesBody(byte[] data) {
        return body(() -> new ByteArrayInputStream(data));
    }

    private static Body body(BodySource source) {
        MessageDigest digest = sha256();
        long length = 0;
        try (InputStream in = source.open()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                length += read;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the data to upload: " + e.getMessage(), e);
        }
        return new Body(source, length, HexFormat.of().formatHex(digest.digest()));
    }

    /** The outcome of an attempt the API answered with a status that is not retried. */
    private record Answer(int status, String detail) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** An attempt that failed in a way worth retrying: a 5xx, a 409, or a download that did not match its SHA-256. */
    private static final class RetryableApiException extends IOException {
        RetryableApiException(String message) {
            super(message);
        }
    }

    private static boolean retryable(int status) {
        return status >= 500 || status == 409;
    }

    private void put(String operation, String what, String url, Body body, String organizationId, String jobId, String stepId) {
        Answer answer = call(operation, "store " + what, "PUT", url, () -> {
            HttpRequest request = request(url, organizationId, jobId, stepId)
                    .header(SHA256_HEADER, body.sha256())
                    .header("Content-Type", "application/octet-stream")
                    .PUT(publisher(body))
                    .build();
            HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            return answer(response.statusCode(), response.body());
        });
        if (!answer.ok()) {
            throw unstored("store " + what, "PUT", url, "the API answered " + answer.status() + detail(answer.detail()), null);
        }
    }

    /** Streams the body with an exact Content-Length, re-opening it for each attempt. */
    private static HttpRequest.BodyPublisher publisher(Body body) {
        if (body.length() == 0) {
            return HttpRequest.BodyPublishers.ofByteArray(new byte[0]);
        }
        return HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(() -> {
            try {
                // Bounded, so a buffer that grew since it was hashed still sends exactly what was hashed.
                return BoundedInputStream.builder().setInputStream(body.source().open())
                        .setMaxCount(body.length()).get();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }), body.length());
    }

    private void delete(String operation, String what, String url, String organizationId, String jobId, String stepId) {
        Answer answer = call(operation, "delete " + what, "DELETE", url, () -> {
            HttpResponse<String> response = send(request(url, organizationId, jobId, stepId).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            return answer(response.statusCode(), response.body());
        });
        if (!answer.ok() && answer.status() != 404) {
            throw new TerraformStateUnavailableException("Could not delete " + what + " through the Terrakube API (DELETE "
                    + url + "): the API answered " + answer.status() + detail(answer.detail()), null);
        }
    }

    /**
     * Downloads {@code url} into {@code target} once its SHA-256 matches the one the API sent.
     *
     * @return false when the API has nothing there (404)
     */
    private boolean get(String operation, String what, String url, File target, String organizationId, String jobId, String stepId) {
        Answer answer = call(operation, "read " + what, "GET", url, () -> {
            HttpResponse<InputStream> response = send(request(url, organizationId, jobId, stepId).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    return answer(response.statusCode(), new String(in.readNBytes(MAX_ERROR_DETAIL), StandardCharsets.UTF_8));
                }
                String expected = response.headers().firstValue(SHA256_HEADER).orElse("");
                if (!expected.matches("[0-9a-fA-F]{64}")) {
                    throw new RetryableApiException("the response has no valid " + SHA256_HEADER + " header");
                }
                writeVerified(in, target, expected);
                return new Answer(200, "");
            }
        });
        if (answer.status() == 404) {
            return false;
        }
        if (!answer.ok()) {
            throw new TerraformStateUnavailableException("Could not read " + what + " from the Terrakube API (GET " + url
                    + "): the API answered " + answer.status() + detail(answer.detail()) + ". Nothing was written to "
                    + target.getAbsolutePath(), null);
        }
        return true;
    }

    /** Streams {@code in} to a file next to {@code target} and moves it into place only when it hashes to {@code expected}. */
    private static void writeVerified(InputStream in, File target, String expected) throws IOException {
        Path targetPath = target.toPath().toAbsolutePath();
        Files.createDirectories(targetPath.getParent());
        Path temp = Files.createTempFile(targetPath.getParent(), target.getName(), ".download");
        try {
            DigestInputStream digesting = new DigestInputStream(in, sha256());
            try (OutputStream out = Files.newOutputStream(temp)) {
                digesting.transferTo(out);
            }
            String actual = HexFormat.of().formatHex(digesting.getMessageDigest().digest());
            if (!actual.equalsIgnoreCase(expected)) {
                throw new RetryableApiException("the downloaded data hashed to " + actual + " but the API sent "
                        + SHA256_HEADER + " " + expected);
            }
            try {
                Files.move(temp, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @FunctionalInterface
    private interface Attempt {
        Answer run() throws Exception;
    }

    /** Runs {@code attempt} with the shared retry and metrics; answers that are not retried come back as they are. */
    private Answer call(String operation, String action, String method, String url, Attempt attempt) {
        try {
            return storageRetryMetrics.withRetry(BACKEND, operation, attempt::run);
        } catch (TerraformStateUnavailableException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw unstored(action, method, url, e.getMessage() + ": " + cause.getMessage(), e);
        }
    }

    private static TerraformStateUnavailableException unstored(String action, String method, String url, String reason, Throwable cause) {
        String outcome = "PUT".equals(method)
                ? ". The API did not confirm the upload, so nothing is treated as stored."
                : ".";
        return new TerraformStateUnavailableException("Could not " + action + " through the Terrakube API ("
                + method + " " + url + "): " + reason + outcome, cause);
    }

    private static Answer answer(int status, String body) throws RetryableApiException {
        if (retryable(status)) {
            throw new RetryableApiException("the API answered " + status + detail(body));
        }
        return new Answer(status, body);
    }

    private static String detail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String trimmed = body.strip();
        return " " + (trimmed.length() > MAX_ERROR_DETAIL ? trimmed.substring(0, MAX_ERROR_DETAIL) + "..." : trimmed);
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http().send(request, handler);
        } catch (InterruptedException e) {
            // Keeps the flag, so the retry backoff stops at once instead of trying again.
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the API", e);
        }
    }

    private HttpRequest.Builder request(String url, String organizationId, String jobId, String stepId) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer "
                        + workspaceSecurity.generateServiceToken(tokenTtlMinutes, organizationId, jobId, stepId));
    }

    private synchronized HttpClient http() {
        if (httpClient == null) {
            // HTTP/1.1: no h2c upgrade on a plain http API URL, which some proxies reject on a request with a body.
            // Redirects are never followed, so the token only ever goes to the API URL.
            httpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(connectTimeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }
        return httpClient;
    }

    // ---- URLs --------------------------------------------------------------------------------------------

    private String base() {
        String url = apiUrl.strip();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String planUrl(String organizationId, String workspaceId, String jobId, String stepId) {
        return String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/step/%s/plan",
                base(), organizationId, workspaceId, jobId, stepId);
    }

    private String artifactsUrl(String organizationId, String workspaceId, String jobId, String stepId) {
        return String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/step/%s/artifacts",
                base(), organizationId, workspaceId, jobId, stepId);
    }

    private String outputUrl(String organizationId, String jobId, String stepId) {
        return String.format("%s/tfoutput/v1/organization/%s/job/%s/step/%s", base(), organizationId, jobId, stepId);
    }

    private static String pathOf(String location) {
        String path = location.strip();
        if (path.contains("://")) {
            try {
                path = URI.create(path).getPath();
            } catch (IllegalArgumentException e) {
                return "";
            }
        }
        return path == null ? "" : path.replace('\\', '/');
    }

    private static boolean isSafeStep(String stepId) {
        return !".".equals(stepId) && !"..".equals(stepId);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
