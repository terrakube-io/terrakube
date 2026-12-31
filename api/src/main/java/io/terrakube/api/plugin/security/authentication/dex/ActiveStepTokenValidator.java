package io.terrakube.api.plugin.security.authentication.dex;

import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenMintingService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenType;

import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Optional;
import java.util.UUID;

@Slf4j
public class ActiveStepTokenValidator implements OAuth2TokenValidator<Jwt> {
    private static final String EXECUTOR_PURPOSE = "executorPurpose";
    private static final String PULL_ATTEMPT = "pullAttempt";
    private static final String INVALID_TOKEN = "invalid_token";

    private final StepRepository stepRepository;

    public ActiveStepTokenValidator(StepRepository stepRepository) {
        this.stepRepository = stepRepository;
    }


    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        try {
            return validateClaims(token);
        } catch (RuntimeException e) {
            log.error("Failed to check runner token lifecycle", e);
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("server_error", "Failed to verify step status", null));
        }
    }

    private OAuth2TokenValidatorResult validateClaims(Jwt token) {
        if (token.hasClaim(PULL_ATTEMPT) && stepRepository.countActivePullAttempt(token.getClaimAsString(PULL_ATTEMPT),
                token.getClaimAsString("stepId"), System.currentTimeMillis()) != 1) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN, "Inactive pull assignment", null));
        }
        InternalTokenType tokenType = InternalTokenClassifier.classify(token.getClaims());
        if (tokenType != InternalTokenType.WORKSPACE_EXECUTOR) {
            return OAuth2TokenValidatorResult.success();
        }

        String stepId = extractStepId(token);
        if (stepId == null || stepId.isBlank()) {
            log.warn("WORKSPACE_EXECUTOR token rejected: missing stepId claim and step in jti");
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN, "Missing stepId in runner token", null));
        }

        UUID stepUuid;
        try {
            stepUuid = UUID.fromString(stepId);
        } catch (IllegalArgumentException e) {
            log.warn("WORKSPACE_EXECUTOR token rejected: malformed stepId: {}", stepId);
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN, "Malformed stepId in runner token", null));
        }

        Optional<Step> stepOptional = stepRepository.findById(stepUuid);
        if (stepOptional.isEmpty()) {
            log.warn("WORKSPACE_EXECUTOR token rejected: step {} does not exist", stepUuid);
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN, "Step not found for runner token", null));
        }

        if (token.hasClaim(EXECUTOR_PURPOSE)) {
            var job = stepOptional.get().getJob();
            if (job == null || job.getWorkspace() == null || job.getOrganization() == null
                    || !job.getWorkspace().getId().toString().equals(token.getClaimAsString("workspaceId"))
                    || !job.getOrganization().getId().toString().equals(token.getClaimAsString("organizationId"))
                    || job.getStatus() == null
                    || !validPurposeStatus(token, job.getStatus())
                    || !String.valueOf(job.getId()).equals(token.getClaimAsString("jobId"))) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN));
            }
        }
        JobStatus status = stepOptional.get().getStatus();
        if (isTerminalStatus(status) && !(status == JobStatus.rejected && isPushArchive(token))) {
            log.warn("WORKSPACE_EXECUTOR token rejected: step {} is in terminal status {}", stepUuid, status);
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(INVALID_TOKEN, "Runner token is revoked: step is in terminal state (" + status + ")", null));
        }

        log.debug("WORKSPACE_EXECUTOR token validated successfully: step {} is in active status {}", stepUuid, status);
        return OAuth2TokenValidatorResult.success();
    }

    private static boolean isPushArchive(Jwt token) {
        return InternalTokenMintingService.REJECTION_ARCHIVE.equals(token.getClaimAsString(EXECUTOR_PURPOSE))
                && !token.hasClaim(PULL_ATTEMPT)
                && Boolean.TRUE.equals(token.getClaimAsBoolean(InternalTokenMintingService.PUSH_ARCHIVE));
    }

    private static boolean validPurposeStatus(Jwt token, JobStatus status) {
        if (InternalTokenMintingService.REJECTION_ARCHIVE.equals(token.getClaimAsString(EXECUTOR_PURPOSE))) {
            return status == JobStatus.rejected && token.hasClaim("configurationVersion")
                    && (token.hasClaim(PULL_ATTEMPT) || isPushArchive(token));
        }
        return ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT.contains(status);
    }

    public static boolean isAllowedExecutorServiceJobStatus(JobStatus status) {
        if (status == null) {
            return false;
        }
        return switch (status) {
            case pending, approved, queue, running, rejected -> true;
            default -> false;
        };
    }

    public static String extractStepId(Jwt token) {
        String stepId = token.getClaimAsString("stepId");
        if (stepId != null && !stepId.isBlank()) {
            return stepId.trim();
        }

        String jti = token.getId();
        if (jti != null && !jti.isBlank()) {
            jti = jti.trim();
            // In Terrakube WorkspaceSecurityImpl, jti is formatted as: jobId + "-" + stepId
            // Two standard 36-char UUIDs separated by a hyphen have length 73 with hyphen at index 36.
            if (jti.length() >= 73 && jti.charAt(36) == '-') {
                return jti.substring(37);
            }
        }
        return null;
    }

    public static boolean isTerminalStatus(JobStatus status) {
        if (status == null) {
            return true;
        }
        return switch (status) {
            case completed, failed, cancelled, rejected, noChanges, notExecuted, NeverExecuted -> true;
            case running, queue, pending, waitingApproval, approved -> false;
            default -> true; // fail-closed on unknown status
        };
    }
}
