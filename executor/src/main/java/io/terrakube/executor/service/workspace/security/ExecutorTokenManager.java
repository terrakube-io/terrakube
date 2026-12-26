package io.terrakube.executor.service.workspace.security;

import io.terrakube.client.model.internal.TokenRefreshResponse;
import io.terrakube.executor.service.mode.TerraformJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the currently executing job's pre-minted {@code WORKSPACE_EXECUTOR} and short-lived
 * {@code EXECUTOR_SERVICE} JWTs in zero-secret mode, refreshing {@code EXECUTOR_SERVICE} via
 * {@code POST /api/v1/internal/tokens/refresh} before expiry.
 */
@Slf4j
@Service
public class ExecutorTokenManager {

    private static final Duration REFRESH_TIMEOUT = Duration.ofSeconds(15);

    private record ActiveTokens(
            String organizationId,
            String workspaceId,
            String jobId,
            String stepId,
            String workspaceToken,
            String executorServiceToken,
            long expiresAtEpochSeconds) {
    }

    private final WebClient webClient;
    private final long refreshLeadSeconds;
    private final AtomicReference<ActiveTokens> activeTokens = new AtomicReference<>();
    private final Object refreshLock = new Object();

    @Autowired
    public ExecutorTokenManager(
            @Value("${io.terrakube.client.url}") String apiBaseUrl,
            ObjectProvider<WebClient.Builder> webClientBuilderProvider,
            @Value("${io.terrakube.executor.bootstrap-auth.refresh-lead-seconds:60}") long refreshLeadSeconds) {
        this(apiBaseUrl, webClientBuilderProvider.getIfAvailable(WebClient::builder), refreshLeadSeconds);
    }

    public ExecutorTokenManager(String apiBaseUrl, WebClient.Builder webClientBuilder, long refreshLeadSeconds) {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new IllegalArgumentException("io.terrakube.client.url must not be blank");
        }
        String normalizedBaseUrl = apiBaseUrl.endsWith("/")
                ? apiBaseUrl.substring(0, apiBaseUrl.length() - 1)
                : apiBaseUrl;
        WebClient.Builder builder = webClientBuilder != null ? webClientBuilder : WebClient.builder();
        this.webClient = builder.clone().baseUrl(normalizedBaseUrl).build();
        this.refreshLeadSeconds = Math.max(0L, refreshLeadSeconds);
    }

    public void register(TerraformJob job) {
        if (job == null) {
            throw new IllegalArgumentException("TerraformJob is required");
        }
        String wsToken = job.getWorkspaceToken();
        String svcToken = job.getExecutorServiceToken();
        if (isBlank(wsToken) || isBlank(svcToken)) {
            throw new IllegalStateException("Claimed TerraformJob is missing pre-minted internal tokens");
        }
        long expiresAt = job.getExecutorServiceTokenExpiresAtEpochSeconds() != null
                ? job.getExecutorServiceTokenExpiresAtEpochSeconds()
                : 0L;
        activeTokens.set(new ActiveTokens(
                job.getOrganizationId(),
                job.getWorkspaceId(),
                job.getJobId(),
                job.getStepId(),
                wsToken,
                svcToken,
                expiresAt));
        // Keep tokens only inside ExecutorTokenManager.
        job.setWorkspaceToken(null);
        job.setExecutorServiceToken(null);
    }

    public void clear() {
        activeTokens.set(null);
    }

    public String getWorkspaceToken(String organizationId, String workspaceId, String jobId, String stepId) {
        ActiveTokens current = activeTokens.get();
        if (current == null) {
            throw new IllegalStateException("No active workspace token is registered");
        }
        if (isBlank(workspaceId) || !workspaceId.equals(current.workspaceId())) {
            throw new IllegalStateException("Requested workspaceId does not match active job");
        }
        if (!isBlank(jobId) && !jobId.equals(current.jobId())) {
            throw new IllegalStateException("Requested jobId does not match active job");
        }
        if (!java.util.Objects.equals(stepId, current.stepId())) {
            throw new IllegalStateException("State credential requires the active step");
        }
        return current.workspaceToken();
    }

    public String getExecutorServiceToken(String organizationId, String jobId, String stepId) {
        ActiveTokens current = activeTokens.get();
        if (current == null) {
            throw new IllegalStateException("No active executor service token is registered");
        }
        if (!isBlank(jobId) && !jobId.equals(current.jobId())) {
            throw new IllegalStateException("Requested jobId does not match active job");
        }
        return ensureFreshServiceToken(current).executorServiceToken();
    }

    public String runnerToken(String purpose, String workspaceId, String jobId, String stepId) {
        ActiveTokens current = activeTokens.get();
        if (current == null || !current.workspaceId().equals(workspaceId)
                || !current.jobId().equals(jobId) || !current.stepId().equals(stepId)) {
            throw new IllegalStateException("Runner token must match active workspace, job and step");
        }
        TokenRefreshResponse result = webClient.post()
                .uri("/api/v1/internal/tokens/runner/{purpose}", purpose)
                .headers(headers -> headers.setBearerAuth(ensureFreshServiceToken(current).executorServiceToken()))
                .retrieve().bodyToMono(TokenRefreshResponse.class).block(REFRESH_TIMEOUT);
        if (result == null || isBlank(result.getToken())) throw new IllegalStateException("Missing runner token");
        return result.getToken();
    }

    public String getActiveExecutorServiceToken() {
        ActiveTokens current = activeTokens.get();
        if (current == null) {
            throw new IllegalStateException("No active executor service token is registered");
        }
        return ensureFreshServiceToken(current).executorServiceToken();
    }

    private ActiveTokens ensureFreshServiceToken(ActiveTokens current) {
        if (!needsRefresh(current)) {
            return current;
        }
        synchronized (refreshLock) {
            ActiveTokens latest = activeTokens.get();
            if (latest == null) {
                throw new IllegalStateException("Active executor service token was cleared during refresh");
            }
            if (!java.util.Objects.equals(latest.stepId(), current.stepId())
                    || !java.util.Objects.equals(latest.jobId(), current.jobId())) {
                throw new IllegalStateException("Active execution changed during refresh");
            }
            if (!needsRefresh(latest)) {
                return latest;
            }
            TokenRefreshResponse refreshed;
            try {
                refreshed = webClient.post()
                        .uri("/api/v1/internal/tokens/refresh")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + latest.executorServiceToken())
                        .retrieve()
                        .bodyToMono(TokenRefreshResponse.class)
                        .block(REFRESH_TIMEOUT);
            } catch (RuntimeException e) {
                long nowEpochSeconds = Instant.now().getEpochSecond();
                if (latest.expiresAtEpochSeconds() > nowEpochSeconds) {
                    log.warn("Failed to refresh EXECUTOR_SERVICE token for job {} ({}); falling back to current unexpired token ({}s remaining)",
                            latest.jobId(), e.getMessage(), latest.expiresAtEpochSeconds() - nowEpochSeconds);
                    return latest;
                }
                throw e;
            }
            if (refreshed == null || isBlank(refreshed.getToken())) {
                long nowEpochSeconds = Instant.now().getEpochSecond();
                if (latest.expiresAtEpochSeconds() > nowEpochSeconds) {
                    log.warn("API returned empty token refresh response for job {}; falling back to current unexpired token ({}s remaining)",
                            latest.jobId(), latest.expiresAtEpochSeconds() - nowEpochSeconds);
                    return latest;
                }
                throw new IllegalStateException("API returned empty token refresh response");
            }
            ActiveTokens updated = new ActiveTokens(
                    latest.organizationId(),
                    latest.workspaceId(),
                    latest.jobId(),
                    latest.stepId(),
                    latest.workspaceToken(),
                    refreshed.getToken(),
                    refreshed.getExpiresAtEpochSeconds());
            if (!activeTokens.compareAndSet(latest, updated))
                throw new IllegalStateException("Active execution ended during refresh");
            return updated;
        }
    }

    private boolean needsRefresh(ActiveTokens tokens) {
        return tokens.expiresAtEpochSeconds() <= 0
                || Instant.now().getEpochSecond() >= tokens.expiresAtEpochSeconds() - refreshLeadSeconds;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
