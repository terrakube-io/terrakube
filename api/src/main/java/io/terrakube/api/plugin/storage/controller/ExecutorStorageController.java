package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.security.authentication.dex.ActiveStepTokenValidator;
import io.terrakube.api.plugin.security.state.StateService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.storage.PayloadTooLargeException;
import io.terrakube.api.plugin.storage.SizeLimitedInputStream;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.UploadSpool;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Internal storage gateway endpoints for Zero-Secret Executors authenticated via short-lived,
 * job/step-bound {@code EXECUTOR_SERVICE} JWTs.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/internal/storage")
public class ExecutorStorageController {

    private static final long DEFAULT_MAX_ARTIFACT_BYTES = 536_870_912L;
    private static final long DEFAULT_MAX_PLAN_BYTES = 104_857_600L;
    private static final long DEFAULT_MAX_OUTPUT_BYTES = 104_857_600L;
    private static final long DEFAULT_PRESIGNED_URL_TTL_SECONDS = 900L;
    private static final Pattern SAFE_STEP_SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern API_PLAN_PATH_PATTERN =
            Pattern.compile("/job(?:Id)?/([^/]+)/step/([^/]+)/terraform\\.tfstate(?:$|[?#])");
    private static final Pattern BUCKET_PLAN_PATH_PATTERN =
            Pattern.compile("/tfstate/([^/]+)/([^/]+)/([^/]+)/([^/]+)/terraformLibrary\\.tfPlan(?:$|[?#])");

    private static final MediaType APPLICATION_GZIP = MediaType.parseMediaType("application/gzip");

    private final StorageTypeService storageTypeService;
    private final ExecutorServiceScope executorServiceScope;
    private final long maxArtifactBytes;
    private final long maxPlanBytes;
    private final long maxOutputBytes;
    private final Duration presignedUrlTtl;
    private StepRepository stepRepository;
    private StateService stateService;
    @Autowired
    io.terrakube.api.plugin.scheduler.job.tcl.TclService tclService;

    @Value("${io.terrakube.storage.internal.plan-url-ttl-seconds:300}")
    long planUrlSeconds = 300;

    private record AuthorizedJob(int jobId, Map<String, Object> claims, Job boundJob) {
    }

    public record PresignedUrlPayload(
            String url,
            String method,
            Map<String, String> headers,
            long expiresAtEpochSeconds,
            String fallbackApiPath,
            String sha256) {
    }

    @Autowired
    void setStepRepository(StepRepository stepRepository) {
        this.stepRepository = stepRepository;
    }

    @Autowired(required = false)
    void setStateService(StateService stateService) {
        this.stateService = stateService;
    }

    public ExecutorStorageController(StorageTypeService storageTypeService, ExecutorServiceScope executorServiceScope) {
        this(storageTypeService, executorServiceScope,
                DEFAULT_MAX_ARTIFACT_BYTES, DEFAULT_MAX_PLAN_BYTES,
                DEFAULT_MAX_OUTPUT_BYTES, DEFAULT_PRESIGNED_URL_TTL_SECONDS);
    }

    @Autowired
    public ExecutorStorageController(
            StorageTypeService storageTypeService,
            ExecutorServiceScope executorServiceScope,
            @Value("${io.terrakube.storage.internal.max-artifact-bytes:536870912}") long maxArtifactBytes,
            @Value("${io.terrakube.storage.internal.max-plan-bytes:104857600}") long maxPlanBytes,
            @Value("${io.terrakube.storage.internal.max-output-bytes:104857600}") long maxOutputBytes,
            @Value("${io.terrakube.storage.internal.presigned-url-ttl-seconds:900}") long presignedUrlTtlSeconds) {
        this.storageTypeService = storageTypeService;
        this.executorServiceScope = executorServiceScope;
        this.maxArtifactBytes = maxArtifactBytes;
        this.maxPlanBytes = maxPlanBytes;
        this.maxOutputBytes = maxOutputBytes;
        this.presignedUrlTtl = Duration.ofSeconds(Math.max(1L, presignedUrlTtlSeconds));
    }

    private final java.util.concurrent.Semaphore planStreams = new java.util.concurrent.Semaphore(8);

    @GetMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/step/{stepId}/{kind:plan|plan-json}")
    public void deliverPlan(@PathVariable String orgId, @PathVariable String wsId, @PathVariable String jobId,
            @PathVariable String stepId, @PathVariable String kind, Authentication authentication,
            HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response) throws IOException {
        int id = validateAndAuthorizePlanRead(authentication, orgId, wsId, jobId, stepId);
        boolean json = "plan-json".equals(kind);
        String job = Integer.toString(id);
        response.setHeader("Cache-Control", "no-store");
        if ("direct".equals(request.getHeader("X-Terrakube-Delivery"))
                && !(storageTypeService instanceof io.terrakube.api.plugin.storage.local.LocalStorageTypeServiceImpl)) {
            var expires = ((JwtAuthenticationToken) authentication).getToken().getExpiresAt();
            long ttl = expires == null ? 0 : Math.min(planUrlSeconds, Duration.between(java.time.Instant.now(), expires).toSeconds());
            if (ttl <= 0) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            var signed = storageTypeService.signPlan(orgId, wsId, job, stepId, json, Duration.ofSeconds(ttl));
            if (signed.isPresent()) {
                response.setStatus(HttpStatus.TEMPORARY_REDIRECT.value());
                response.setHeader("Location", signed.get().url());
                return;
            }
            // A backend may be able to read the plan without permission to sign URLs.
        }
        if (!planStreams.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try (InputStream source = storageTypeService.openPlan(orgId, wsId, job, stepId, json)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND))) {
            response.setContentType(json ? "application/json" : "application/octet-stream");
            new SizeLimitedInputStream(source, maxPlanBytes).transferTo(response.getOutputStream());
        } finally {
            planStreams.release();
        }
    }

    @PutMapping("/organization/{orgId}/workspace/{wsId}/job/{jobId}/step/{stepId}/plan")
    public ResponseEntity<Void> uploadPlan(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, wsId, jobId, stepId, false);
        long contentLength = enforceContentLength(request, maxPlanBytes);
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxPlanBytes)) {
            storageTypeService.saveTerraformPlan(orgId, wsId, String.valueOf(parsedJobId), stepId, bounded, contentLength);
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/organization/{orgId}/workspace/{wsId}/job/{jobId}/step/{stepId}/plan-json")
    public ResponseEntity<Void> uploadPlanJson(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, wsId, jobId, stepId, false);
        long contentLength = enforceContentLength(request, maxPlanBytes);
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxPlanBytes)) {
            storageTypeService.saveTerraformPlanJson(orgId, wsId, String.valueOf(parsedJobId), stepId, bounded, contentLength);
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/organization/{orgId}/job/{jobId}/step/{stepId}/output")
    public ResponseEntity<Void> uploadStepOutput(
            @PathVariable String orgId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, null, jobId, stepId, true);
        long contentLength = enforceContentLength(request, maxOutputBytes);
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxOutputBytes)) {
            storageTypeService.saveStepOutput(orgId, String.valueOf(parsedJobId), stepId, bounded, contentLength);
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/organization/{orgId}/job/{jobId}/step/{stepId}/output-parts/{partNumber}")
    public ResponseEntity<Void> uploadStepOutputPart(
            @PathVariable String orgId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            @PathVariable int partNumber,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        validatePartNumber(partNumber);
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, null, jobId, stepId, true);
        long contentLength = enforceContentLength(request, maxOutputBytes);
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxOutputBytes)) {
            storageTypeService.saveStepOutputPart(orgId, String.valueOf(parsedJobId), stepId, partNumber, bounded, contentLength);
        }
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/organization/{orgId}/job/{jobId}/step/{stepId}/output-parts/{partNumber}")
    public ResponseEntity<Void> deleteStepOutputPart(
            @PathVariable String orgId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            @PathVariable int partNumber,
            Authentication authentication) {
        validatePartNumber(partNumber);
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, null, jobId, stepId, true);
        storageTypeService.deleteStepOutputPart(orgId, String.valueOf(parsedJobId), stepId, partNumber);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/organization/{orgId}/job/{jobId}/step/{stepId}/output-parts")
    public ResponseEntity<Void> deleteStepOutputParts(
            @PathVariable String orgId,
            @PathVariable String jobId,
            @PathVariable String stepId,
            Authentication authentication) {
        int parsedJobId = validateAndAuthorizeStepWrite(authentication, orgId, null, jobId, stepId, true);
        storageTypeService.deleteStepOutputParts(orgId, String.valueOf(parsedJobId), stepId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts/upload-url",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PresignedUrlPayload> getArtifactUploadUrl(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @RequestParam(name = "forceStreaming", defaultValue = "false") boolean forceStreaming,
            Authentication authentication) {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        String stepId = extractAndValidateTokenStepId(authorized.claims(), authorized.jobId());
        String fallbackPath = artifactContentPath(orgId, wsId, authorized.jobId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(toPayload(null, fallbackPath));
    }

    @GetMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts/download-url",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PresignedUrlPayload> getArtifactDownloadUrl(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @RequestParam(name = "forceStreaming", defaultValue = "false") boolean forceStreaming,
            Authentication authentication) {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        String stepId = extractArtifactStepIdFromLocation(
                authorized.boundJob().getTerraformPlanArtifacts(), orgId, wsId, authorized.jobId());
        String fallbackPath = artifactContentPath(orgId, wsId, authorized.jobId());
        Optional<PresignedUrl> presigned = forceStreaming
                ? Optional.empty()
                : storageTypeService.generateArtifactDownloadUrl(orgId, wsId, authorized.jobId(), stepId, presignedUrlTtl);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(toPayload(presigned.orElse(null), fallbackPath));
    }

    @PutMapping("/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts/content")
    public ResponseEntity<Void> uploadArtifactsContent(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        String stepId = extractAndValidateTokenStepId(authorized.claims(), authorized.jobId());
        enforceContentLength(request, maxArtifactBytes);
        Path file;
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxArtifactBytes)) {
            file = UploadSpool.spool("artifact-" + jobId, bounded, null);
        }
        try (InputStream content = Files.newInputStream(file)) {
            validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
            extractAndValidateTokenStepId(authorized.claims(), authorized.jobId());
            var expires = ((JwtAuthenticationToken) authentication).getToken().getExpiresAt();
            if (expires == null || !expires.isAfter(java.time.Instant.now())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Expired upload credential");
            }
            storageTypeService.saveJobArtifactsStream(orgId, wsId, authorized.jobId(), stepId, content, Files.size(file));
        } finally {
            UploadSpool.delete(file);
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts/content",
            produces = "application/gzip")
    public ResponseEntity<StreamingResponseBody> downloadArtifactsContent(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            Authentication authentication) {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        String stepId = extractArtifactStepIdFromLocation(
                authorized.boundJob().getTerraformPlanArtifacts(), orgId, wsId, authorized.jobId());
        Optional<InputStream> artifactStream = storageTypeService.openJobArtifactsStream(
                orgId, wsId, authorized.jobId(), stepId);
        if (artifactStream.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        InputStream stream = artifactStream.get();
        StreamingResponseBody body = outputStream -> {
            try (stream) {
                stream.transferTo(outputStream);
            }
        };
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(APPLICATION_GZIP)
                .body(body);
    }

    @DeleteMapping({
            "/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts/content",
            "/organization/{orgId}/workspace/{wsId}/job/{jobId}/artifacts"
    })
    public ResponseEntity<Void> deleteArtifacts(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            Authentication authentication) {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        extractAndValidateTokenStepId(authorized.claims(), authorized.jobId());
        storageTypeService.deleteJobArtifacts(orgId, wsId, authorized.jobId());
        return ResponseEntity.noContent().build();
    }

    @PutMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/state/{stateFilename}.json",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> uploadStateJson(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @PathVariable String stateFilename,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        return handleStateHistoryUpload(orgId, wsId, jobId, stateFilename, authentication, request, false);
    }

    @PutMapping(value = "/organization/{orgId}/workspace/{wsId}/job/{jobId}/state/{stateFilename}.raw.json",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> uploadRawState(
            @PathVariable String orgId,
            @PathVariable String wsId,
            @PathVariable String jobId,
            @PathVariable String stateFilename,
            Authentication authentication,
            HttpServletRequest request) throws IOException {
        return handleStateHistoryUpload(orgId, wsId, jobId, stateFilename, authentication, request, true);
    }

    private ResponseEntity<Void> handleStateHistoryUpload(
            String orgId,
            String wsId,
            String jobId,
            String stateFilename,
            Authentication authentication,
            HttpServletRequest request,
            boolean rawState) throws IOException {
        AuthorizedJob authorized = validateAndAuthorizeJobWorkspace(authentication, orgId, wsId, jobId);
        requireUuid(stateFilename, "stateFilename");
        String stepId = extractAndValidateTokenStepId(authorized.claims(), authorized.jobId());
        if (stepId == null || stateService == null || !stateService.isStepWriteAuthorized(UUID.fromString(stepId))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Step is not authorized to write state history");
        }
        enforceContentLength(request, maxPlanBytes);

        Path spooled;
        try (InputStream bounded = new SizeLimitedInputStream(request.getInputStream(), maxPlanBytes)) {
            spooled = UploadSpool.spool("state-" + stateFilename, bounded, null);
        }
        try {
            long contentLength = Files.size(spooled);
            if (rawState && isBlankFile(spooled)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Raw state payload must not be blank");
            }
            if (rawState) {
                storageTypeService.saveRawStateHistory(orgId, wsId, stateFilename, spooled, contentLength);
            } else {
                storageTypeService.saveTerraformStateJsonHistory(orgId, wsId, stateFilename, spooled, contentLength);
            }
            return ResponseEntity.noContent().build();
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    private static boolean isBlankFile(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                for (int i = 0; i < read; i++) {
                    if (!Character.isWhitespace(buffer[i] & 0xFF)) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    private int validateAndAuthorizeStepWrite(
            Authentication authentication, String orgId, String wsId, String jobId, String stepId, boolean allowRejected) {
        Map<String, Object> claims = requireExecutorServiceClaims(authentication);
        requireUuid(orgId, "orgId");
        UUID stepUuid = requireUuid(stepId, "stepId");
        int parsedJobId = requirePositiveJobId(jobId);

        boolean orgScopeOk;
        if (wsId != null) {
            requireUuid(wsId, "wsId");
            orgScopeOk = executorServiceScope.coversWorkspaceInOrganization(claims, orgId, wsId);
        } else {
            orgScopeOk = executorServiceScope.coversOrganization(claims, orgId);
        }

        if (!orgScopeOk || !executorServiceScope.coversJob(claims, parsedJobId) || !stepMatches(claims, stepId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token scope does not cover target step");
        }
        Job boundJob = requireActiveBoundJob(claims, allowRejected);
        verifyActiveStep(stepUuid, parsedJobId, allowRejected && boundJob.getStatus() == JobStatus.rejected);
        return parsedJobId;
    }

    private AuthorizedJob validateAndAuthorizeJobWorkspace(Authentication authentication, String orgId, String wsId, String jobId) {
        Map<String, Object> claims = requireExecutorServiceClaims(authentication);
        requireUuid(orgId, "orgId");
        requireUuid(wsId, "wsId");
        int parsedJobId = requirePositiveJobId(jobId);

        if (!executorServiceScope.coversWorkspaceInOrganization(claims, orgId, wsId)
                || !executorServiceScope.coversJob(claims, parsedJobId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token scope does not cover target job/workspace");
        }
        Job boundJob = requireActiveBoundJob(claims, false);
        return new AuthorizedJob(parsedJobId, claims, boundJob);
    }

    private int validateAndAuthorizePlanRead(
            Authentication authentication, String orgId, String wsId, String jobId, String stepId) {
        Map<String, Object> claims = requireExecutorServiceClaims(authentication);
        requireUuid(orgId, "orgId");
        requireUuid(wsId, "wsId");
        requireUuid(stepId, "stepId");
        int parsedJobId = requirePositiveJobId(jobId);

        if (!executorServiceScope.coversWorkspaceInOrganization(claims, orgId, wsId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token scope does not cover target workspace");
        }
        Job boundJob = requireActiveBoundJob(claims, false);
        String reader = extractAndValidateTokenStepId(claims, boundJob.getId());
        boolean sameJob = boundJob.getId() == parsedJobId;
        if (!sameJob && (!stepId.equals(boundJob.getEvaluationSourceStep())
                || !isReferencedPlanForDriftEvaluation(boundJob, orgId, wsId, parsedJobId, stepId)
                || !validEvaluation(boundJob, reader, parsedJobId, stepId))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token scope does not cover target job/workspace");
        }
        return parsedJobId;
    }

    private Job requireActiveBoundJob(Map<String, Object> claims, boolean allowRejected) {
        Job boundJob = executorServiceScope.boundJob(claims)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Bound job not found"));
        JobStatus status = boundJob.getStatus();
        boolean active = status != null && ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT.contains(status);
        if (!active && !(allowRejected && status == JobStatus.rejected
                && (!claims.containsKey("executorPurpose") || "reject".equals(claims.get("executorPurpose"))))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Bound job " + boundJob.getId() + " is not in an active execution status (" + status + ")");
        }
        return boundJob;
    }

    private void verifyActiveStep(UUID stepUuid, int expectedJobId, boolean allowTerminalForRejectedJob) {
        Step step = stepRepository.findById(stepUuid)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Target step not found"));
        if (step.getJob() == null || step.getJob().getId() != expectedJobId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Target step does not belong to bound job");
        }
        if (!allowTerminalForRejectedJob && ActiveStepTokenValidator.isTerminalStatus(step.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Target step " + stepUuid + " is in terminal status (" + step.getStatus() + ")");
        }
    }

    private String extractAndValidateTokenStepId(Map<String, Object> claims, int expectedJobId) {
        Object rawStepId = claims.get("stepId");
        if (rawStepId == null || rawStepId.toString().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Step credential required");
        }
        UUID stepUuid = requireUuid(rawStepId.toString(), "stepId");
        verifyActiveStep(stepUuid, expectedJobId, false);
        return stepUuid.toString();
    }

    private boolean validEvaluation(Job evaluation, String reader, int producer, String source) {
        Step active = stepRepository.findById(UUID.fromString(reader)).orElse(null);
        Step plan = stepRepository.findById(UUID.fromString(source)).orElse(null);
        if (active == null || plan == null || plan.getJob() == null) return false;
        Job job = plan.getJob();
        return job.getId() == producer && job.getStatus() == JobStatus.completed
                && plan.getStatus() == JobStatus.completed
                && job.getOrganization().getId().equals(evaluation.getOrganization().getId())
                && job.getWorkspace().getId().equals(evaluation.getWorkspace().getId())
                && "policyEvaluation".equals(tclService.getFlowTypeForStep(evaluation, active.getStepNumber()))
                && isEvaluationPlan(tclService.getFlowTypeForStep(job, plan.getStepNumber()));
    }

    private static boolean isEvaluationPlan(String flow) {
        return "terraformPlan".equals(flow) || "terraformPlanDestroy".equals(flow);
    }

    public static String sourceStep(String url) {
        if (url == null) return null;
        String path = extractPath(url);
        Matcher api = API_PLAN_PATH_PATTERN.matcher(path);
        Matcher bucket = BUCKET_PLAN_PATH_PATTERN.matcher(path);
        return api.find() ? api.group(2) : bucket.find() ? bucket.group(4) : null;
    }

    private static boolean isReferencedPlanForDriftEvaluation(
            Job boundJob, String orgId, String wsId, int requestedJobId, String requestedStepId) {
        String recordedPlanUrl = boundJob.getTerraformPlan();
        if (recordedPlanUrl == null || recordedPlanUrl.isBlank()) {
            return false;
        }
        String path = extractPath(recordedPlanUrl);
        Matcher apiMatcher = API_PLAN_PATH_PATTERN.matcher(path);
        if (apiMatcher.find()) {
            return String.valueOf(requestedJobId).equals(apiMatcher.group(1))
                    && requestedStepId.trim().equalsIgnoreCase(apiMatcher.group(2).trim());
        }
        Matcher bucketMatcher = BUCKET_PLAN_PATH_PATTERN.matcher(path);
        if (bucketMatcher.find()) {
            return orgId.equals(bucketMatcher.group(1))
                    && wsId.equals(bucketMatcher.group(2))
                    && String.valueOf(requestedJobId).equals(bucketMatcher.group(3))
                    && requestedStepId.trim().equalsIgnoreCase(bucketMatcher.group(4).trim());
        }
        return false;
    }

    static String extractArtifactStepIdFromLocation(String location, String orgId, String wsId, int jobId) {
        if (location == null || location.isBlank()) {
            return null;
        }
        String path = extractPath(location);
        String[] rawSegments = path.replace('\\', '/').split("/");
        java.util.List<String> segments = new java.util.ArrayList<>();
        for (String segment : rawSegments) {
            if (!segment.isEmpty()) {
                segments.add(segment);
            }
        }
        if (segments.size() < 6) {
            return null;
        }
        java.util.List<String> tail = segments.subList(segments.size() - 6, segments.size());
        String stepId = tail.get(4);
        boolean matches = "plan-artifacts".equals(tail.get(0))
                && orgId.equals(tail.get(1))
                && wsId.equals(tail.get(2))
                && String.valueOf(jobId).equals(tail.get(3))
                && SAFE_STEP_SEGMENT.matcher(stepId).matches()
                && !".".equals(stepId)
                && !"..".equals(stepId)
                && "plan-artifacts.tar.gz".equals(tail.get(5));
        return matches ? stepId : null;
    }

    private static String extractPath(String location) {
        if (location.contains("://")) {
            try {
                String path = URI.create(location).getPath();
                if (path != null) {
                    return path;
                }
            } catch (IllegalArgumentException ignored) {
                // Fall back to raw location when non-URI characters are present
            }
        }
        return location;
    }

    private static Map<String, Object> requireExecutorServiceClaims(Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Executor service token required");
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        if (!ExecutorServiceScope.isExecutorService(claims)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token is not an EXECUTOR_SERVICE token");
        }
        return claims;
    }

    private static boolean stepMatches(Map<String, Object> claims, String stepId) {
        Object tokenStepId = claims.get("stepId");
        return tokenStepId != null && stepId.trim().equalsIgnoreCase(tokenStepId.toString().trim());
    }

    private static UUID requireUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " is required");
        }
        try {
            UUID parsed = UUID.fromString(raw);
            if (!parsed.toString().equals(raw)) throw new IllegalArgumentException("Noncanonical identifier");
            return parsed;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " must be a valid UUID");
        }
    }

    private static int requirePositiveJobId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "jobId is required");
        }
        try {
            int jobId = Integer.parseInt(raw.trim());
            if (jobId < 1) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "jobId must be positive");
            }
            return jobId;
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "jobId must be an integer");
        }
    }

    private static void validatePartNumber(int partNumber) {
        if (partNumber < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "partNumber must be >= 1");
        }
    }

    private static long enforceContentLength(HttpServletRequest request, long maxBytes) {
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBytes) {
            throw new PayloadTooLargeException(
                    "Content-Length " + contentLength + " exceeds maximum allowed size of " + maxBytes + " bytes");
        }
        return contentLength;
    }

    private static String artifactContentPath(String orgId, String wsId, int jobId) {
        return String.format("/api/v1/internal/storage/organization/%s/workspace/%s/job/%d/artifacts/content",
                orgId, wsId, jobId);
    }

    private static PresignedUrlPayload toPayload(PresignedUrl presigned, String fallbackPath) {
        if (presigned == null) {
            return new PresignedUrlPayload(null, null, Map.of(), 0L, fallbackPath, null);
        }
        return new PresignedUrlPayload(
                presigned.url(),
                presigned.method(),
                presigned.headers(),
                presigned.expiresAt() != null ? presigned.expiresAt().getEpochSecond() : 0L,
                fallbackPath,
                null);
    }
}
