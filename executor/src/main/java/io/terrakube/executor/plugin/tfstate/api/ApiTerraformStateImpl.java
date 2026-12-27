package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.internal.PresignedUrlResponse;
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
import io.terrakube.executor.service.common.ApiBinaryCacheClient;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.StepOutputPartWriter;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.terraform.cache.BinaryArchiveLocator;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-secret {@link TerraformState} implementation delegating all plan, artifact, output, state history,
 * and binary cache I/O through Terrakube API endpoints (and short-lived presigned URLs), requiring zero
 * cloud storage SDKs, storage keys, or Redis credentials inside the executor container.
 */
@Slf4j
@Builder
@Getter
@Setter
public class ApiTerraformStateImpl implements TerraformState {

    private static final String TERRAFORM_PLAN_FILE = "terraformLibrary.tfPlan";
    private static final String TERRAFORM_PLAN_JSON_FILE = "plan.json";
    private static final Duration HTTP_REQUEST_TIMEOUT = Duration.ofMinutes(5);
    private static final Pattern STEP_FROM_API_PLAN_URL = Pattern.compile("/step/([^/]+)/terraform\\.tfstate");
    private static final Pattern STEP_FROM_BUCKET_PLAN_URL = Pattern.compile("/([^/]+)/terraformLibrary\\.tfPlan");
    private static final Pattern JOB_AND_STEP_FROM_API_PLAN_URL =
            Pattern.compile("/job(?:Id)?/([^/]+)/step/([^/]+)/terraform\\.tfstate");
    private static final Pattern JOB_AND_STEP_FROM_BUCKET_PLAN_URL =
            Pattern.compile("/tfstate/[^/]+/[^/]+/([^/]+)/([^/]+)/terraformLibrary\\.tfPlan");

    private record PlanCoordinates(String jobId, String stepId) {
    }
    private static final Set<String> RESTRICTED_HTTP_HEADERS = Set.of(
            "host", "content-length", "connection", "transfer-encoding", "upgrade");

    @NonNull
    private TerrakubeClient terrakubeClient;

    @NonNull
    private TerraformStatePathService terraformStatePathService;

    @NonNull
    private TerraformOutputPathService terraformOutputPathService;

    @Builder.Default
    private TerraformStateMetadataService terraformStateMetadataService = new TerraformStateMetadataService(null);

    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    @Builder.Default
    private WorkspaceSecurity workspaceSecurity = null;

    @Builder.Default
    private ExecutorTokenManager executorTokenManager = null;

    @Builder.Default
    private boolean bootstrapAuthEnabled = false;

    @Builder.Default
    private ApiBinaryCacheClient apiBinaryCacheClient = null;

    @NonNull
    private String apiBaseUrl;

    @Builder.Default
    private HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @Builder.Default
    private HttpClient presignedHttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @Override
    public String getBackendStateFile(String organizationId, String workspaceId, File workingDirectory, String terraformVersion) {
        // Outer HttpTerraformStateImpl generates terrakube_override.tf and TF_HTTP_* credentials.
        return null;
    }

    @Override
    public String saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        File tfPlan = new File(workingDirectory, TERRAFORM_PLAN_FILE);
        if (!tfPlan.exists()) {
            return null;
        }
        String basePath = String.format(
                "/api/v1/internal/storage/organization/%s/workspace/%s/job/%s/step/%s",
                organizationId, workspaceId, jobId, stepId);

        uploadFileWithBearer(basePath + "/plan", tfPlan, "application/octet-stream",
                organizationId, jobId, stepId, "plan-write");

        File tfPlanJson = new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE);
        if (tfPlanJson.exists()) {
            uploadFileWithBearer(basePath + "/plan-json", tfPlanJson, "application/json",
                    organizationId, jobId, stepId, "plan-json-write");
        }
        return terraformStatePathService.getTerraformBinaryPlanPath(organizationId, workspaceId, jobId, stepId);
    }

    @Override
    public boolean downloadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        return downloadPlanArtifact(organizationId, workspaceId, jobId, stepId,
                new File(workingDirectory, TERRAFORM_PLAN_FILE), "plan", "plan-read");
    }

    @Override
    public boolean downloadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        return downloadPlanArtifact(organizationId, workspaceId, jobId, stepId,
                new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE), "plan-json", "plan-json-read");
    }

    private boolean downloadPlanArtifact(String organizationId, String workspaceId, String jobId, String fallbackStepId,
                                         File targetFile, String suffix, String metricOp) {
        String recordedPlanUrl = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan();
        if (recordedPlanUrl == null || recordedPlanUrl.isBlank()) {
            return false;
        }
        PlanCoordinates coords = extractPlanCoordinates(recordedPlanUrl, jobId, fallbackStepId);
        String path = String.format(
                "/api/v1/internal/storage/organization/%s/workspace/%s/job/%s/step/%s/%s",
                organizationId, workspaceId, coords.jobId(), coords.stepId(), suffix);

        try {
            return Boolean.TRUE.equals(storageRetryMetrics.withRetry("api", metricOp, () -> {
                String token = resolveServiceToken(organizationId, jobId, fallbackStepId);
                boolean stream = isForceStreaming();
                HttpRequest request = HttpRequest.newBuilder(buildApiUri(path))
                        .timeout(HTTP_REQUEST_TIMEOUT)
                        .header("X-Terrakube-Delivery", stream ? "stream" : "direct")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .GET().build();
                Path temporary = Files.createTempFile(targetFile.toPath().getParent(), "plan-", ".part");
                try {
                    HttpResponse<Path> response = httpClient.send(request, HttpResponse.BodyHandlers.ofFile(temporary));
                    if (response.statusCode() == 307 && !stream) {
                        // Never forward API credentials to object storage.
                        URI location = URI.create(response.headers().firstValue("Location").orElseThrow());
                        var direct = HttpRequest.newBuilder(location).GET().timeout(HTTP_REQUEST_TIMEOUT).build();
                        Files.deleteIfExists(temporary);
                        response = httpClient.send(direct, HttpResponse.BodyHandlers.ofFile(temporary));
                    }
                    if (response.statusCode() == 404) return false;
                    if (response.statusCode() == 401 || response.statusCode() == 403) {
                        throw new SecurityException("Plan download denied");
                    }
                    if (response.statusCode() != 200 || Files.size(temporary) == 0) {
                        throw new IOException("Incomplete plan download");
                    }
                    Files.move(temporary, targetFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return true;
                } catch (IOException transfer) {
                    throw new IOException(stream ? "API plan transfer failed" :
                            "Plan transfer failed. For restricted networks set TERRAKUBE_STORAGE_API_STREAMING=true");
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }));
        } catch (RuntimeException e) {
            throw asUnavailable("Failed reading plan artifact " + path, e);
        }
    }

    static PlanCoordinates extractPlanCoordinates(String recordedPlanUrl, String fallbackJobId, String fallbackStepId) {
        if (recordedPlanUrl != null) {
            Matcher apiPairMatcher = JOB_AND_STEP_FROM_API_PLAN_URL.matcher(recordedPlanUrl);
            if (apiPairMatcher.find()) {
                return new PlanCoordinates(apiPairMatcher.group(1), apiPairMatcher.group(2));
            }
            Matcher bucketPairMatcher = JOB_AND_STEP_FROM_BUCKET_PLAN_URL.matcher(recordedPlanUrl);
            if (bucketPairMatcher.find()) {
                return new PlanCoordinates(bucketPairMatcher.group(1), bucketPairMatcher.group(2));
            }
        }
        return new PlanCoordinates(fallbackJobId, extractPlanStepId(recordedPlanUrl, fallbackStepId));
    }

    static String extractPlanStepId(String recordedPlanUrl, String fallbackStepId) {
        if (recordedPlanUrl != null) {
            Matcher apiMatcher = STEP_FROM_API_PLAN_URL.matcher(recordedPlanUrl);
            if (apiMatcher.find()) {
                return apiMatcher.group(1);
            }
            Matcher bucketMatcher = STEP_FROM_BUCKET_PLAN_URL.matcher(recordedPlanUrl);
            if (bucketMatcher.find()) {
                return bucketMatcher.group(1);
            }
        }
        return fallbackStepId;
    }

    @Override
    public String saveArtifacts(String organizationId, String workspaceId, String jobId, String stepId, File bundle) {
        PresignedUrlResponse presigned = bootstrapAuthEnabled ? null : terrakubeClient.requestArtifactUploadUrl(organizationId, workspaceId, jobId);
        String fallbackPath = presigned != null && presigned.getFallbackApiPath() != null && !presigned.getFallbackApiPath().isBlank()
                ? presigned.getFallbackApiPath()
                : String.format("/api/v1/internal/storage/organization/%s/workspace/%s/job/%s/artifacts/content",
                        organizationId, workspaceId, jobId);

        boolean forceStreaming = bootstrapAuthEnabled || isForceStreaming();
        boolean uploadedPresigned = false;
        if (!forceStreaming && presigned != null && presigned.getUrl() != null && !presigned.getUrl().isBlank()) {
            try {
                uploadFilePresigned(presigned.getUrl(), presigned.getHeaders(), bundle);
                uploadedPresigned = true;
            } catch (RuntimeException | IOException e) {
                log.warn("Presigned artifact upload failed for job {}, falling back to API streaming: {}", jobId, e.getMessage());
            }
        }
        if (!uploadedPresigned) {
            uploadFileWithBearer(fallbackPath, bundle, "application/gzip",
                    organizationId, jobId, stepId, "artifacts-write");
        }
        if (stepId != null && !stepId.isBlank()) {
            return buildApiUri("/api/v1/internal/storage/"
                    + ArtifactStorageKeys.key(organizationId, workspaceId, jobId, stepId)).toString();
        }
        return buildApiUri(fallbackPath).toString();
    }

    @Override
    public String downloadArtifacts(String organizationId, String workspaceId, String jobId, File target)
            throws ArtifactVerificationException {
        JobAttributes attributes = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes();
        String location = attributes.getTerraformPlanArtifacts();
        if (location == null || location.isBlank()) {
            return null;
        }
        PresignedUrlResponse presigned = terrakubeClient.requestArtifactDownloadUrl(organizationId, workspaceId, jobId);
        String fallbackPath = presigned != null && presigned.getFallbackApiPath() != null && !presigned.getFallbackApiPath().isBlank()
                ? presigned.getFallbackApiPath()
                : String.format("/api/v1/internal/storage/organization/%s/workspace/%s/job/%s/artifacts/content",
                        organizationId, workspaceId, jobId);

        boolean forceStreaming = isForceStreaming();
        boolean downloadedPresigned = false;
        if (!forceStreaming && presigned != null && presigned.getUrl() != null && !presigned.getUrl().isBlank()) {
            try {
                downloadPresigned(presigned.getUrl(), target);
                downloadedPresigned = true;
            } catch (RuntimeException | IOException e) {
                log.warn("Presigned artifact download failed for job {}, falling back to API streaming: {}", jobId, e.getMessage());
            }
        }
        if (!downloadedPresigned) {
            try {
                boolean found = Boolean.TRUE.equals(storageRetryMetrics.withRetry("api", "artifacts-read", () -> {
                    String token = resolveServiceToken(organizationId, jobId, null);
                    HttpRequest request = HttpRequest.newBuilder(buildApiUri(fallbackPath))
                            .timeout(HTTP_REQUEST_TIMEOUT)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .GET()
                            .build();
                    Files.deleteIfExists(target.toPath());
                    HttpResponse<Path> response = httpClient.send(request, HttpResponse.BodyHandlers.ofFile(target.toPath()));
                    if (response.statusCode() == 404) {
                        Files.deleteIfExists(target.toPath());
                        return false;
                    }
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        Files.deleteIfExists(target.toPath());
                        throw new IOException("Unexpected HTTP " + response.statusCode() + " reading " + fallbackPath);
                    }
                    return true;
                }));
                if (!found) {
                    throw new ArtifactVerificationException("Plan artifacts bundle for job " + jobId + " is missing");
                }
            } catch (ArtifactVerificationException e) {
                throw e;
            } catch (RuntimeException e) {
                throw asUnavailable("Failed downloading plan artifacts for job " + jobId, e);
            }
        }
        return attributes.getTerraformPlanArtifactsChecksum() == null ? "" : attributes.getTerraformPlanArtifactsChecksum();
    }

    @Override
    public void deleteArtifacts(String organizationId, String workspaceId, String jobId) {
        try {
            terrakubeClient.deleteJobArtifacts(organizationId, workspaceId, jobId);
        } catch (RuntimeException e) {
            log.warn("Could not delete plan artifacts for job {} via API: {}", jobId, e.getMessage());
        }
    }

    @Override
    public void saveStateJson(TerraformJob terraformJob, String applyJSON, String rawState) {
        if (applyJSON == null) {
            return;
        }
        String stateFilename = UUID.randomUUID().toString();
        String basePath = String.format(
                "/api/v1/internal/storage/organization/%s/workspace/%s/job/%s/state/%s",
                terraformJob.getOrganizationId(), terraformJob.getWorkspaceId(), terraformJob.getJobId(), stateFilename);

        uploadBytesWithBearer(basePath + ".json", applyJSON.getBytes(StandardCharsets.UTF_8),
                terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), "state-write");
        if (rawState != null && !rawState.isBlank()) {
            uploadBytesWithBearer(basePath + ".raw.json", rawState.getBytes(StandardCharsets.UTF_8),
                    terraformJob.getOrganizationId(), terraformJob.getJobId(), terraformJob.getStepId(), "state-write");
        }

        String stateUrl = terraformStatePathService.getStateJsonPath(
                terraformJob.getOrganizationId(), terraformJob.getWorkspaceId(), stateFilename);
        HistoryRequest historyRequest = new HistoryRequest();
        History newHistory = new History();
        newHistory.setType("history");
        HistoryAttributes historyAttributes = new HistoryAttributes();
        TerraformStateMetadata metadata = terraformStateMetadataService.extractMetadata(rawState);
        historyAttributes.setOutput(stateUrl);
        historyAttributes.setSerial(metadata.getSerial());
        historyAttributes.setMd5(metadata.getMd5());
        historyAttributes.setLineage(metadata.getLineage());
        historyAttributes.setJobReference(terraformJob.getJobId());
        newHistory.setAttributes(historyAttributes);
        historyRequest.setData(newHistory);

        terrakubeClient.createHistory(historyRequest, terraformJob.getOrganizationId(), terraformJob.getWorkspaceId());
    }

    @Override
    public String saveBufferedOutput(String organizationId, String jobId, String stepId,
                                     StepOutputBuffer output, String outputError) {
        if (output == null) {
            return null;
        }
        String path = String.format(
                "/api/v1/internal/storage/organization/%s/job/%s/step/%s/output",
                organizationId, jobId, stepId);
        putStreamWithBearer(path, () -> openBufferStreamUnchecked(output, outputError), "text/plain",
                organizationId, jobId, stepId, "output-write");
        return terraformOutputPathService.getOutputPath(organizationId, jobId, stepId);
    }

    @Override
    public boolean saveOutputPart(String organizationId, String jobId, String stepId,
                                  int partNumber, StepOutputPartWriter.PartSource data) throws IOException {
        String path = String.format(
                "/api/v1/internal/storage/organization/%s/job/%s/step/%s/output-parts/%d",
                organizationId, jobId, stepId, partNumber);
        try {
            putStreamWithBearer(path, () -> openPartStreamUnchecked(data), "text/plain",
                    organizationId, jobId, stepId, "output-part-write");
            return true;
        } catch (TerraformStateUnavailableException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed archiving output part " + partNumber, e);
        }
    }

    @Override
    public void deleteOutputParts(String organizationId, String jobId, String stepId) {
        String path = String.format(
                "/api/v1/internal/storage/organization/%s/job/%s/step/%s/output-parts",
                organizationId, jobId, stepId);
        try {
            String token = resolveServiceToken(organizationId, jobId, stepId);
            HttpRequest request = HttpRequest.newBuilder(buildApiUri(path))
                    .timeout(HTTP_REQUEST_TIMEOUT)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .DELETE()
                    .build();
            httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not delete output parts for step {}: {}", stepId, e.getMessage());
        }
    }

    @Override
    public boolean saveTerraformBinary(String version, boolean tofu, String os, String arch, File binaryFile) {
        return false;
    }

    @Override
    public boolean downloadTerraformBinary(String version, boolean tofu, String os, String arch, File targetFile) {
        if (apiBinaryCacheClient == null || !apiBinaryCacheClient.isEnabled()) {
            return false;
        }
        try {
            String tool = tofu ? "tofu" : "terraform";
            return apiBinaryCacheClient.downloadVerifiedBinary(
                    tool, version, os, arch, targetFile, Instant.now().plusSeconds(180)).isPresent();
        } catch (RuntimeException e) {
            log.warn("API binary cache download failed for {} {}: {}", tofu ? "tofu" : "terraform", version, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean saveOpaBinary(String version, String os, String arch, File sourceFile) {
        return false;
    }

    @Override
    public boolean downloadOpaBinary(String version, String os, String arch, File targetFile) {
        if (apiBinaryCacheClient == null || !apiBinaryCacheClient.isEnabled()) {
            return false;
        }
        try {
            return apiBinaryCacheClient.downloadVerifiedBinary(
                    "opa", version, os, arch, targetFile, Instant.now().plusSeconds(180)).isPresent();
        } catch (RuntimeException e) {
            log.warn("API binary cache download failed for OPA {}: {}", version, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean saveInfracostBinary(String version, String os, String arch, File sourceFile) {
        return false;
    }

    @Override
    public boolean downloadInfracostBinary(String version, String os, String arch, File targetFile) {
        if (apiBinaryCacheClient == null || !apiBinaryCacheClient.isEnabled()) {
            return false;
        }
        try {
            return apiBinaryCacheClient.downloadVerifiedBinary(
                    "infracost", version, os, arch, targetFile, Instant.now().plusSeconds(180)).isPresent();
        } catch (RuntimeException e) {
            log.warn("API binary cache download failed for Infracost {}: {}", version, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean saveInfracostChecksum(String version, String os, String arch, String sha256Hex) {
        return false;
    }

    @Override
    public String spoolContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data) {
        // StructuredOutputPersistenceQueue relies on in-memory retry in zero-secret mode.
        return null;
    }

    private void uploadFilePresigned(String url, Map<String, String> headers, File file) throws IOException {
        storageRetryMetrics.withRetry("api", "artifacts-presigned-write", () -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(HTTP_REQUEST_TIMEOUT)
                    .PUT(HttpRequest.BodyPublishers.ofFile(file.toPath()));
            if (headers != null) {
                headers.forEach((name, value) -> {
                    if (name != null && value != null && !RESTRICTED_HTTP_HEADERS.contains(name.toLowerCase())) {
                        builder.header(name, value);
                    }
                });
            }
            HttpResponse<Void> response = presignedHttpClient.send(builder.build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("Presigned upload failed with HTTP " + response.statusCode());
            }
            return null;
        });
    }

    private void downloadPresigned(String url, File target) throws IOException {
        storageRetryMetrics.withRetry("api", "artifacts-presigned-read", () -> {
            Files.deleteIfExists(target.toPath());
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(HTTP_REQUEST_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<Path> response = presignedHttpClient.send(request, HttpResponse.BodyHandlers.ofFile(target.toPath()));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                Files.deleteIfExists(target.toPath());
                throw new IOException("Presigned download failed with HTTP " + status);
            }
            return null;
        });
    }

    private void uploadFileWithBearer(String path, File file, String contentType,
                                      String organizationId, String jobId, String stepId, String metricOp) {
        putStreamWithBearer(path, () -> openFileStreamUnchecked(file), contentType,
                organizationId, jobId, stepId, metricOp);
    }

    private void uploadBytesWithBearer(String path, byte[] bytes,
                                       String organizationId, String jobId, String stepId, String metricOp) {
        try {
            storageRetryMetrics.withRetry("api", metricOp, () -> {
                String token = resolveServiceToken(organizationId, jobId, stepId);
                HttpRequest request = HttpRequest.newBuilder(buildApiUri(path))
                        .timeout(HTTP_REQUEST_TIMEOUT)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(HttpHeaders.CONTENT_TYPE, "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .build();
                HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IOException("Unexpected HTTP " + response.statusCode() + " uploading " + path);
                }
                return null;
            });
        } catch (RuntimeException e) {
            throw asUnavailable("Failed uploading " + path, e);
        }
    }

    private void putStreamWithBearer(String path, Supplier<InputStream> streamSupplier, String contentType,
                                     String organizationId, String jobId, String stepId, String metricOp) {
        try {
            storageRetryMetrics.withRetry("api", metricOp, () -> {
                String token = resolveServiceToken(organizationId, jobId, stepId);
                HttpRequest request = HttpRequest.newBuilder(buildApiUri(path))
                        .timeout(HTTP_REQUEST_TIMEOUT)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(HttpHeaders.CONTENT_TYPE, contentType)
                        .PUT(HttpRequest.BodyPublishers.ofInputStream(streamSupplier))
                        .build();
                HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IOException("Unexpected HTTP " + response.statusCode() + " uploading " + path);
                }
                return null;
            });
        } catch (RuntimeException e) {
            throw asUnavailable("Failed uploading " + path, e);
        }
    }

    private static boolean isForceStreaming() {
        if ("true".equalsIgnoreCase(System.getenv("TERRAKUBE_STORAGE_API_STREAMING"))) {
            return true;
        }
        TerraformJob job = JobContextHolder.get();
        if (job == null) {
            return false;
        }
        if (job.isUseApiStorageStreaming()) {
            return true;
        }
        return job.getEnvironmentVariables() != null
                && "true".equalsIgnoreCase(job.getEnvironmentVariables().get("TERRAKUBE_STORAGE_API_STREAMING"));
    }

    private String resolveServiceToken(String organizationId, String jobId, String stepId) {
        if (bootstrapAuthEnabled) {
            if (executorTokenManager == null) throw new IllegalStateException("Bootstrap token manager required");
            return (jobId == null || jobId.isBlank())
                    ? executorTokenManager.getActiveExecutorServiceToken()
                    : executorTokenManager.getExecutorServiceToken(organizationId, jobId, stepId);
        }
        if (workspaceSecurity != null) {
            return workspaceSecurity.generateServiceToken(15, organizationId, jobId, stepId);
        }
        if (executorTokenManager != null) {
            return (jobId == null || jobId.isBlank())
                    ? executorTokenManager.getActiveExecutorServiceToken()
                    : executorTokenManager.getExecutorServiceToken(organizationId, jobId, stepId);
        }
        return "";
    }

    private URI buildApiUri(String path) {
        String base = apiBaseUrl.endsWith("/") ? apiBaseUrl.substring(0, apiBaseUrl.length() - 1) : apiBaseUrl;
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        return URI.create(base + normalizedPath);
    }

    private static InputStream openFileStreamUnchecked(File file) {
        try {
            return Files.newInputStream(file.toPath());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static InputStream openBufferStreamUnchecked(StepOutputBuffer buffer, String suffix) {
        try {
            return buffer.openStream(suffix);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static InputStream openPartStreamUnchecked(StepOutputPartWriter.PartSource source) {
        try {
            return source.open();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static TerraformStateUnavailableException asUnavailable(String message, RuntimeException e) {
        if (e instanceof TerraformStateUnavailableException unavailable) {
            return unavailable;
        }
        return new TerraformStateUnavailableException(message, e);
    }
}
