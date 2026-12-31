package io.terrakube.api.plugin.security.token;

import io.jsonwebtoken.Jwts;
import io.terrakube.api.rs.job.Job;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;

/**
 * Mints scoped internal JWTs on the API side so zero-secret executors never need
 * {@code InternalSecret} to sign tokens locally.
 */
@Service
public class InternalTokenMintingService {

    public static final String PUSH_ARCHIVE = "pushRejectionArchive";
    public static final String REJECTION_ARCHIVE = "reject-content";
    private static final String ISSUER = InternalTokenClassifier.INTERNAL_ISSUER;
    private static final String SUBJECT = InternalTokenClassifier.SUBJECT_EXECUTOR;
    private static final String EMAIL = "no-reply@terrakube.io";
    private static final String NAME = "TerrakubeInternal Client";

    private final SecretKey signingKey;
    private final int executorServiceTokenTtlMinutes;
    private final int workspaceTokenTtlMinutes;

    public record MintedToken(String token, long expiresAtEpochSeconds) {
    }

    public InternalTokenMintingService(
            @Value("${io.terrakube.token.internal}") String internalSecret,
            @Value("${io.terrakube.internal.executor-service-token-ttl-minutes:5}") int executorServiceTokenTtlMinutes,
            @Value("${io.terrakube.internal.workspace-token-ttl-minutes:360}") int workspaceTokenTtlMinutes) {
        if (internalSecret == null || internalSecret.isBlank()) {
            throw new IllegalArgumentException("io.terrakube.token.internal must not be blank");
        }
        if (executorServiceTokenTtlMinutes <= 0) {
            throw new IllegalArgumentException("executorServiceTokenTtlMinutes must be positive");
        }
        if (workspaceTokenTtlMinutes <= 0) {
            throw new IllegalArgumentException("workspaceTokenTtlMinutes must be positive");
        }
        this.signingKey = Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(internalSecret));
        this.executorServiceTokenTtlMinutes = executorServiceTokenTtlMinutes;
        this.workspaceTokenTtlMinutes = workspaceTokenTtlMinutes;
    }

    public MintedToken mintWorkspaceExecutorToken(String organizationId, String workspaceId, String jobId, String stepId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("workspaceId is required for a WORKSPACE_EXECUTOR token");
        }
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required for a WORKSPACE_EXECUTOR token");
        }
        if (stepId == null || stepId.isBlank()) {
            throw new IllegalArgumentException("stepId is required for a WORKSPACE_EXECUTOR token");
        }
        return sign(workspaceTokenTtlMinutes, organizationId, workspaceId, jobId, stepId);
    }

    public MintedToken mintExecutorServiceToken(String organizationId, String jobId, String stepId) {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required for an EXECUTOR_SERVICE token");
        }
        return sign(executorServiceTokenTtlMinutes, organizationId, null, jobId, stepId);
    }

    public long deadline(boolean rejected) {
        int minutes = rejected ? executorServiceTokenTtlMinutes : workspaceTokenTtlMinutes;
        return Instant.now().plus(minutes, ChronoUnit.MINUTES).getEpochSecond();
    }

    @Value("${io.terrakube.internal.registry-token-ttl-minutes:15}")
    public void setRegistryMinutes(int minutes) {
        if (minutes <= 0) throw new IllegalArgumentException("Registry token lifetime must be positive");
        this.registryMinutes = minutes;
    }

    private int registryMinutes = 15;

    public MintedToken scoped(String purpose, String org, String workspace, String job, String step, long deadline) {
        return scoped(purpose, org, workspace, job, step, deadline, null);
    }

    public MintedToken scoped(String purpose, String org, String workspace, String job, String step, long deadline, String attempt) {
        int minutes = switch (purpose) {
            case "registry" -> registryMinutes;
            case "state", "remote-state-read" -> workspaceTokenTtlMinutes;
            case "remote" -> 1;
            case "script" -> 5;
            case "service", "reject" -> executorServiceTokenTtlMinutes;
            default -> throw new IllegalArgumentException("Unknown token purpose");
        };
        return sign(minutes, org, workspace, job, step, new Scope(purpose, deadline, attempt, null));
    }

    private MintedToken sign(int ttlMinutes, String organizationId, String workspaceId, String jobId, String stepId) {
        return sign(ttlMinutes, organizationId, workspaceId, jobId, stepId, new Scope(null, Long.MAX_VALUE, null, null));
    }

    private record Scope(String purpose, long deadline, String attempt, String archive) {}

    public MintedToken rejectionArchive(Job job, String step, long deadline, String attempt, String archive) {
        return sign(1, job.getOrganization().getId().toString(), job.getWorkspace().getId().toString(),
                String.valueOf(job.getId()), step, new Scope(REJECTION_ARCHIVE, deadline, attempt, archive));
    }

    private MintedToken sign(int ttlMinutes, String organizationId, String workspaceId, String jobId,
                             String stepId, Scope scope) {
        String purpose = scope.purpose();
        long deadline = scope.deadline();
        String attempt = scope.attempt();
        Instant now = Instant.now();
        Instant expiresAt = Instant.ofEpochSecond(Math.min(deadline, now.plus(ttlMinutes, ChronoUnit.MINUTES).getEpochSecond()));
        if (!expiresAt.isAfter(now)) throw new IllegalArgumentException("Execution expired");
        String jti = (stepId != null && !stepId.isBlank()) ? (jobId + "-" + stepId) : jobId;

        var builder = Jwts.builder()
                .header().type("JWT").and()
                .issuer(ISSUER)
                .subject(SUBJECT)
                .audience().add(ISSUER).and()
                .id(jti)
                .claim("email", EMAIL)
                .claim("email_verified", true)
                .claim("name", NAME)
                .claim("jobId", jobId)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt));

        if (scope.archive() != null) {
            builder.claim("configurationVersion", scope.archive());
            if (attempt == null) builder.claim(PUSH_ARCHIVE, true);
        }
        if (purpose != null) {
            builder.claim("executionDeadline", deadline).claim("executorPurpose", purpose);
        }
        if (organizationId != null && !organizationId.isBlank()) {
            builder.claim("organizationId", organizationId);
        }
        if (workspaceId != null && !workspaceId.isBlank()) {
            builder.claim("workspaceId", workspaceId);
        }
        if (stepId != null && !stepId.isBlank()) {
            builder.claim("stepId", stepId);
            if (attempt != null) builder.claim("pullAttempt", attempt);
        }

        return new MintedToken(builder.signWith(signingKey).compact(), expiresAt.getEpochSecond());
    }
}
