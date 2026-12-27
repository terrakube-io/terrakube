package io.terrakube.api.plugin.vcs;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitbucketTokenService;
import io.terrakube.api.plugin.vcs.provider.exception.TokenException;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.convert.Jsr310Converters.DateToInstantConverter;
import org.springframework.data.convert.Jsr310Converters.InstantToDateConverter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;

import static org.springframework.util.StringUtils.hasText;

@Service
@Slf4j
public class OAuthRecovery implements OAuthTokenReader {
    private static final SecureRandom JITTER = new SecureRandom();
    private static final int MAX_DELAY_SECONDS = 900;
    static final Duration WINDOW = Duration.ofMinutes(5);
    private final VcsRepository repository;
    private final GitLabTokenService gitLab;
    private final BitbucketTokenService bitbucket;
    private final AzDevOpsTokenService azure;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private final Clock clock = Clock.systemUTC();
    private final MeterRegistry metrics;

    public OAuthRecovery(VcsRepository repository, GitLabTokenService gitLab, BitbucketTokenService bitbucket,
            AzDevOpsTokenService azure, ObjectMapper mapper, PlatformTransactionManager manager, MeterRegistry metrics) {
        this.repository = repository;
        this.gitLab = gitLab;
        this.bitbucket = bitbucket;
        this.azure = azure;
        this.mapper = mapper;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(manager);
        // A caller may already have a stale Vcs in its persistence context. Commit rotation independently.
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(5);
    }

    private boolean supported(Vcs vcs) {
        return VcsOAuthStateService.usesOAuth(vcs) && vcs.getVcsType() != VcsType.GITHUB;
    }

    private boolean usableAt(Vcs vcs, Instant instant) {
        return vcs.getStatus() == VcsStatus.COMPLETED && hasText(vcs.getAccessToken())
                && vcs.getTokenExpiration() != null
                && DateToInstantConverter.INSTANCE.convert(vcs.getTokenExpiration()).isAfter(instant);
    }

    @Override
    public String accessToken(Vcs vcs) {
        if (!supported(vcs) || usableAt(vcs, clock.instant()) || (vcs.getTokenExpiration() == null
                && !hasText(vcs.getRefreshToken()) && vcs.getStatus() != VcsStatus.ERROR)) {
            return vcs.getAccessToken();
        }
        // Only Quartz may renew tokens. Requests never wait for a worker or attempt a token exchange.
        throw new OAuthUnavailableException(!hasText(vcs.getRefreshToken()));
    }

    // Hold a database row lock only while claiming or publishing, never across provider I/O.
    public void refresh(UUID id, String trigger) {
        String claim = UUID.randomUUID().toString();
        Vcs snapshot = transaction.execute(tx -> {
            Vcs v = repository.lockForRefresh(id).orElse(null);
            if (v != null && due(v, "legacy".equals(trigger))) {
                v.setRefreshClaim(claim);
                // Provider calls time out within 30 seconds. A dead worker cannot block renewal forever.
                v.setRefreshAfter(InstantToDateConverter.INSTANCE.convert(clock.instant().plusSeconds(90)));
            }
            return v;
        });
        if (snapshot == null || !claim.equals(snapshot.getRefreshClaim())) {
            return;
        }

        Result result = exchange(snapshot);
        Vcs published = transaction.execute(tx -> publish(snapshot, claim, result));
        if (published == null) {
            // Another claim or a new OAuth authorization superseded this response.
            return;
        }
        String outcome = result.outcome();
        if (result.reason == null) {
            log.info("VCS OAuth refresh provider={} trigger={} outcome={} id={}", published.getVcsType(), trigger, outcome, id);
        } else {
            log.warn("VCS OAuth refresh provider={} trigger={} outcome={} id={} reason={}",
                    published.getVcsType(), trigger, outcome, id, result.reason);
        }
        metrics.counter("terrakube.vcs.oauth.refresh", "provider", published.getVcsType().name(),
                "trigger", trigger, "outcome", outcome).increment();
    }

    private Vcs publish(Vcs snapshot, String claim, Result result) {
        Vcs v = repository.lockForRefresh(snapshot.getId()).orElse(null);
        if (v == null || !claim.equals(v.getRefreshClaim()) || !supported(v)
                || snapshot.getVcsType() != v.getVcsType() || snapshot.getStatus() != v.getStatus()
                || !Objects.equals(snapshot.getClientId(), v.getClientId())
                || !Objects.equals(snapshot.getEndpoint(), v.getEndpoint())
                || !Objects.equals(snapshot.getRefreshToken(), v.getRefreshToken())) {
            return null;
        }
        v.setRefreshClaim(null);
        v.setRefreshAfter(null);
        v.setRefreshFailures(null);
        if (result.access != null) {
            v.setAccessToken(result.access);
            if (hasText(result.refresh)) {
                v.setRefreshToken(result.refresh);
            }
            v.setTokenExpiration(InstantToDateConverter.INSTANCE.convert(result.expiration));
            v.setStatus(VcsStatus.COMPLETED);
        } else if (result.revoked) {
            v.setRefreshToken(null);
            v.setAccessToken(null);
            v.setStatus(VcsStatus.ERROR);
        } else {
            scheduleRetry(v, snapshot.getRefreshFailures(), result.retryAfter);
        }
        return v;
    }

    private void scheduleRetry(Vcs v, Integer previousFailures, long retryAfter) {
        int failures = previousFailures == null ? 1 : Math.min(7, previousFailures + 1);
        long delay = Math.min(MAX_DELAY_SECONDS, 15L << (failures - 1));
        long seconds = JITTER.nextLong(delay / 2, delay + 1);
        Instant next = clock.instant().plusSeconds(Math.max(seconds, retryAfter));
        v.setRefreshFailures(failures);
        v.setRefreshAfter(InstantToDateConverter.INSTANCE.convert(next));
    }

    private boolean due(Vcs v, boolean legacy) {
        if (!supported(v) || !hasText(v.getRefreshToken())) return false;
        Instant now = clock.instant();
        if (v.getRefreshAfter() != null && DateToInstantConverter.INSTANCE.convert(v.getRefreshAfter()).isAfter(now)) {
            return false;
        }
        return v.getStatus() == VcsStatus.ERROR
                || (v.getStatus() == VcsStatus.COMPLETED && (legacy || !usableAt(v, now.plus(WINDOW))));
    }

    private record Result(String access, String refresh, Instant expiration, boolean revoked, long retryAfter, String reason) {
        String outcome() {
            if (access != null) return "success";
            return revoked ? "reconnect" : "retry";
        }
    }

    private Result renewed(String access, String refresh, int seconds) {
        if (!hasText(access) || seconds <= 0) {
            throw new IllegalArgumentException("Incomplete OAuth response");
        }
        return new Result(access, refresh, clock.instant().plusSeconds(seconds), false, 0, null);
    }

    private Result exchange(Vcs v) {
        try {
            return switch (v.getVcsType()) {
                case GITLAB -> {
                    var token = gitLab.refreshAccessToken(v.getId().toString(), v.getClientId(), v.getClientSecret(),
                            v.getRefreshToken(), v.getCallback(), v.getEndpoint());
                    yield renewed(token.getAccess_token(), token.getRefresh_token(), token.getExpires_in());
                }
                case BITBUCKET -> {
                    var token = bitbucket.refreshAccessToken(v.getClientId(), v.getClientSecret(),
                            v.getRefreshToken(), v.getEndpoint());
                    yield renewed(token.getAccess_token(), token.getRefresh_token(), token.getExpires_in());
                }
                case AZURE_DEVOPS -> {
                    var token = azure.refreshAccessToken(v.getId().toString(), v.getClientSecret(),
                            v.getRefreshToken(), v.getCallback(), v.getEndpoint());
                    yield renewed(token.getAccess_token(), token.getRefresh_token(), token.getExpires_in());
                }
                default -> throw new IllegalArgumentException("Unsupported OAuth provider");
            };
        } catch (WebClientResponseException e) {
            return new Result(null, null, null, invalidGrant(e), retryAfter(e.getHeaders().getFirst("Retry-After"), clock.instant()),
                    "HTTP_" + e.getStatusCode().value());
        } catch (TokenException | RuntimeException e) {
            // OAuth clients may include credentials in exception messages.
            return new Result(null, null, null, false, 0, e.getClass().getSimpleName());
        }
    }

    private boolean invalidGrant(WebClientResponseException e) {
        if (e.getStatusCode().value() != 400 && e.getStatusCode().value() != 401) {
            return false;
        }
        try {
            return "invalid_grant".equals(mapper.readTree(e.getResponseBodyAsByteArray()).path("error").asText());
        } catch (java.io.IOException | RuntimeException _) {
            return false;
        }
    }

    static long retryAfter(String header, Instant now) {
        if (header == null || header.isBlank()) return 0;
        String value = header.trim();
        if (value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            // Saturate before parsing an arbitrarily large number can overflow.
            int seconds = 0;
            for (int i = 0; i < value.length(); i++) {
                seconds = seconds * 10 + (value.charAt(i) - '0');
                if (seconds >= MAX_DELAY_SECONDS) return MAX_DELAY_SECONDS;
            }
            return seconds;
        }
        try {
            var deadline = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(now, deadline);
            return Math.clamp(delay.toSeconds() + (delay.getNano() == 0 ? 0 : 1), 0, MAX_DELAY_SECONDS);
        } catch (java.time.DateTimeException _) {
            return 0;
        }
    }
}
