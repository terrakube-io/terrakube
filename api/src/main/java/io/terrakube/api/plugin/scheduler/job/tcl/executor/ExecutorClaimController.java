package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.security.authentication.dex.ActiveStepTokenValidator;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenMintingService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.security.interfaces.RSAPublicKey;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Internal endpoints used by zero-secret executors to claim staged job contexts via a single-use
 * bootstrap token and to refresh short-lived {@code EXECUTOR_SERVICE} JWTs while a job/step is active.
 */
@Slf4j
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "io.terrakube.executor.bootstrap-auth.enabled", havingValue = "true")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/internal")
public class ExecutorClaimController {

    private final ExecutorBootstrapTokenService bootstrapTokenService;
    private final ExecutorServiceScope executorServiceScope;
    private final JobRepository jobRepository;
    private final StepRepository stepRepository;
    private final InternalTokenMintingService tokenMintingService;
    private final ObjectMapper objectMapper;

    public record ClaimRequest(String bootstrapToken, String ephemeralPublicKey) {
    }

    public record TokenRefreshResponse(String token, long expiresAtEpochSeconds) {
    }

    @PostMapping(
            value = "/executor/claim",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<EnvelopeCrypto.EncryptedEnvelope> claim(@RequestBody ClaimRequest request) {
        if (request == null || request.bootstrapToken() == null || request.bootstrapToken().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bootstrapToken is required");
        }
        RSAPublicKey publicKey;
        try {
            publicKey = EnvelopeCrypto.parseAndValidateRsaPublicKey(request.ephemeralPublicKey());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        Optional<String> contextJson = bootstrapTokenService.consumeJson(request.bootstrapToken().trim());
        if (contextJson.isEmpty()) {
            return unauthorizedNoStore();
        }

        ExecutorContext context;
        try {
            context = objectMapper.readValue(contextJson.get(), ExecutorContext.class);
        } catch (Exception e) {
            log.warn("Failed to deserialize staged ExecutorContext during claim: {}", e.getMessage());
            return unauthorizedNoStore();
        }

        return hydrate(context, publicKey, null);
    }

    public ResponseEntity<EnvelopeCrypto.EncryptedEnvelope> hydrate(ExecutorContext context, RSAPublicKey publicKey, String attempt) {
        Job active = activeExecutionClaim(context);
        if (active == null) return unauthorizedNoStore();
        boolean rejected = active.getStatus() == JobStatus.rejected;
        long deadline = tokenMintingService.deadline(rejected);
        var workspaceToken = tokenMintingService.scoped("state", context.getOrganizationId(),
                context.getWorkspaceId(), context.getJobId(), context.getStepId(), deadline, attempt);
        var serviceToken = tokenMintingService.scoped(rejected ? "reject" : "service", context.getOrganizationId(),
                null, context.getJobId(), context.getStepId(), deadline, attempt);
        context.setWorkspaceToken(workspaceToken.token());
        context.setExecutorServiceToken(serviceToken.token());
        context.setExecutorServiceTokenExpiresAtEpochSeconds(serviceToken.expiresAtEpochSeconds());

        if (context.getBootstrapAttempt() != null) {
            if (!bootstrapTokenService.finish(context.getBootstrapAttempt())) return unauthorizedNoStore();
            context.setBootstrapAttempt(null);
        }
        String hydratedJson;
        try {
            hydratedJson = objectMapper.writeValueAsString(context);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize claimed ExecutorContext", e);
        }

        EnvelopeCrypto.EncryptedEnvelope envelope = EnvelopeCrypto.encrypt(hydratedJson, publicKey);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(envelope);
    }

    @PostMapping(value = "/tokens/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TokenRefreshResponse> refreshToken(Authentication authentication) {
        return issue(authentication, "service");
    }

    @PostMapping("/tokens/runner/{purpose:registry|script|remote|remote-state-read}")
    public ResponseEntity<TokenRefreshResponse> runnerToken(Authentication authentication,
            @org.springframework.web.bind.annotation.PathVariable String purpose) {
        return issue(authentication, purpose);
    }

    private ResponseEntity<TokenRefreshResponse> rejectionArchive(Job job, Step step, long deadline, String attempt) {
        // Push dispatch closes the approval immediately, before the worker downloads its input.
        boolean closedPushApproval = attempt == null && step.getStatus() == JobStatus.rejected;
        if (job.getOverrideSource() == null
                || (!closedPushApproval && ActiveStepTokenValidator.isTerminalStatus(step.getStatus()))) {
            return unauthorizedNoStore();
        }
        var match = ARCHIVE.matcher(job.getOverrideSource());
        if (!match.find()) return unauthorizedNoStore();
        var token = tokenMintingService.rejectionArchive(job, step.getId().toString(), deadline, attempt, match.group(1));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new TokenRefreshResponse(token.token(), token.expiresAtEpochSeconds()));
    }

    private static final java.util.regex.Pattern ARCHIVE = java.util.regex.Pattern.compile(
            "/remote/tfe/v2/configuration-versions/([a-fA-F0-9-]{36})/terraformContent[.]tar[.]gz$");

    private ResponseEntity<TokenRefreshResponse> issue(Authentication authentication, String purpose) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)
                || !ExecutorServiceScope.isExecutorService(jwt.getTokenAttributes())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        Job job = executorServiceScope.boundJob(claims).orElse(null);
        if (job == null || job.getStatus() == null || job.getOrganization() == null
                || !(claims.get("executionDeadline") instanceof Number deadline)
                || deadline.longValue() <= java.time.Instant.now().getEpochSecond()
                || !(claims.get("stepId") instanceof String stepId)) return unauthorizedNoStore();

        String attempt = jwt.getToken().getClaimAsString("pullAttempt");
        return issueForStep(job, stepId, deadline.longValue(), purpose, claims.get("executorPurpose"), attempt);
    }

    private ResponseEntity<TokenRefreshResponse> issueForStep(Job job, String stepId, long deadline, String purpose,
                                                               Object issuerPurpose, String attempt) {
        // A rejection hook can fetch only the immutable configuration it was assigned.
        boolean rejected = "reject".equals(issuerPurpose) && job.getStatus() == JobStatus.rejected;
        boolean archive = rejected && "remote".equals(purpose);
        boolean hook = rejected && ("script".equals(purpose) || archive);
        if (!hook && (!"service".equals(issuerPurpose)
                || !ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT.contains(job.getStatus()))) {
            return unauthorizedNoStore();
        }
        Step step = tokenStep(stepId);
        if (step == null || step.getJob() == null || step.getJob().getId() != job.getId()
                || (!hook && ActiveStepTokenValidator.isTerminalStatus(step.getStatus()))) return unauthorizedNoStore();
        String workspace = null;
        if (!"service".equals(purpose)) {
            if (job.getWorkspace() == null) return unauthorizedNoStore();
            workspace = job.getWorkspace().getId().toString();
        }
        if (archive) return rejectionArchive(job, step, deadline, attempt);
        var refreshed = tokenMintingService.scoped(purpose, job.getOrganization().getId().toString(),
                workspace, String.valueOf(job.getId()), stepId, deadline, attempt);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new TokenRefreshResponse(refreshed.token(), refreshed.expiresAtEpochSeconds()));
    }

    private Step tokenStep(String stepId) {
        try {
            return stepRepository.findById(UUID.fromString(stepId)).orElse(null);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private Job activeExecutionClaim(ExecutorContext context) {
        if (context == null || isBlank(context.getJobId()) || isBlank(context.getStepId())
                || isBlank(context.getWorkspaceId()) || isBlank(context.getOrganizationId())) {
            log.warn("Rejecting bootstrap claim with incomplete job/step/workspace/organization identifiers");
            return null;
        }
        int jobId;
        UUID stepUuid;
        try {
            jobId = Integer.parseInt(context.getJobId().trim());
            stepUuid = UUID.fromString(context.getStepId().trim());
        } catch (IllegalArgumentException e) {
            log.warn("Rejecting bootstrap claim with malformed jobId/stepId: jobId={} stepId={}",
                    context.getJobId(), context.getStepId());
            return null;
        }

        Optional<Job> jobOpt = jobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            log.warn("Rejecting bootstrap claim for non-existent job {}", jobId);
            return null;
        }
        Job job = jobOpt.get();
        if (job.getOrganization() == null || job.getOrganization().getId() == null
                || !job.getOrganization().getId().toString().equals(context.getOrganizationId().trim())) {
            log.warn("Rejecting bootstrap claim for job {} due to organization mismatch", jobId);
            return null;
        }
        if (!ActiveStepTokenValidator.isAllowedExecutorServiceJobStatus(job.getStatus())) {
            log.warn("Rejecting bootstrap claim for job {} in inactive status {}", jobId, job.getStatus());
            return null;
        }

        Optional<Step> stepOpt = stepRepository.findById(stepUuid);
        if (stepOpt.isEmpty()) {
            log.warn("Rejecting bootstrap claim for non-existent step {} of job {}", stepUuid, jobId);
            return null;
        }
        Step step = stepOpt.get();
        if (step.getJob() == null || step.getJob().getId() != job.getId()) {
            log.warn("Rejecting bootstrap claim because step {} does not belong to job {}", stepUuid, jobId);
            return null;
        }
        // Approval onReject hooks run while the job is in rejected and after the approval step has been failed.
        if (job.getStatus() != JobStatus.rejected && ActiveStepTokenValidator.isTerminalStatus(step.getStatus())) {
            log.warn("Rejecting bootstrap claim for job {} because step {} is in terminal status {}",
                    jobId, stepUuid, step.getStatus());
            return null;
        }
        if (job.getWorkspace() == null || !job.getWorkspace().getId().toString().equals(context.getWorkspaceId())) return null;
        return job;
    }

    private static <T> ResponseEntity<T> unauthorizedNoStore() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
