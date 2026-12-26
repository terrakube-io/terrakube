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
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.util.StringUtils.hasText;

@Service
@Slf4j
public class OAuthRecovery implements OAuthTokenReader {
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

    private boolean usable(Vcs vcs) {
        return vcs.getStatus() == VcsStatus.COMPLETED && hasText(vcs.getAccessToken())
                && vcs.getTokenExpiration() != null && vcs.getTokenExpiration().toInstant().isAfter(clock.instant());
    }

    @Override
    public String accessToken(Vcs vcs) {
        if (!supported(vcs) || usable(vcs) || (vcs.getTokenExpiration() == null
                && !hasText(vcs.getRefreshToken()) && vcs.getStatus() != VcsStatus.ERROR)) {
            return vcs.getAccessToken();
        }
        Vcs current = refresh(vcs.getId(), "request");
        // The startup sweep or another request may already own the rotating credential.
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (current != null && current.getRefreshClaim() != null && System.nanoTime() < deadline) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            current = transaction.execute(tx -> repository.findById(vcs.getId()).orElse(null));
        }
        if (current != null && usable(current)) {
            return current.getAccessToken();
        }
        throw new OAuthUnavailableException(current != null && !hasText(current.getRefreshToken()));
    }

    // Hold a database row lock only while claiming or publishing, never across provider I/O.
    public Vcs refresh(UUID id, String trigger) {
        String claim = UUID.randomUUID().toString();
        Vcs snapshot = transaction.execute(tx -> {
            Vcs v = repository.lockForRefresh(id).orElse(null);
            if (v != null && due(v)) {
                v.setRefreshClaim(claim);
                // Provider calls time out within 30 seconds. A dead worker cannot block renewal forever.
                v.setRefreshAfter(Date.from(clock.instant().plusSeconds(90)));
            }
            return v;
        });
        if (snapshot == null || !claim.equals(snapshot.getRefreshClaim())) {
            return snapshot;
        }

        Result result = exchange(snapshot);
        Vcs published = transaction.execute(tx -> {
            Vcs v = repository.lockForRefresh(id).orElse(null);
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
                v.setTokenExpiration(result.expiration);
                v.setStatus(VcsStatus.COMPLETED);
            } else if (result.revoked) {
                v.setRefreshToken(null);
                v.setAccessToken(null);
                v.setStatus(VcsStatus.ERROR);
            } else {
                int failures = snapshot.getRefreshFailures() == null ? 1 : Math.min(7, snapshot.getRefreshFailures() + 1);
                long delay = Math.min(900, 15L << (failures - 1));
                long seconds = ThreadLocalRandom.current().nextLong(delay / 2, delay + 1);
                v.setRefreshFailures(failures);
                v.setRefreshAfter(Date.from(clock.instant().plusSeconds(Math.max(seconds, result.retryAfter))));
            }
            return v;
        });
        if (published == null) {
            // Another claim or a new OAuth authorization superseded this response.
            return transaction.execute(tx -> repository.findById(id).orElse(null));
        }
        String outcome = result.access != null ? "success" : result.revoked ? "reconnect" : "retry";
        log.info("VCS OAuth refresh provider={} trigger={} outcome={} id={}", published.getVcsType(), trigger, outcome, id);
        metrics.counter("terrakube.vcs.oauth.refresh", "provider", published.getVcsType().name(),
                "trigger", trigger, "outcome", outcome).increment();
        return published;
    }

    private boolean due(Vcs v) {
        return supported(v) && hasText(v.getRefreshToken())
                && (v.getRefreshAfter() == null || !v.getRefreshAfter().toInstant().isAfter(clock.instant()))
                && (v.getStatus() == VcsStatus.ERROR || (v.getStatus() == VcsStatus.COMPLETED
                && (!usable(v) || !v.getTokenExpiration().toInstant().isAfter(clock.instant().plus(WINDOW)))));
    }

    private record Result(String access, String refresh, Date expiration, boolean revoked, long retryAfter) {}

    private Result renewed(String access, String refresh, int seconds) {
        if (!hasText(access) || seconds <= 0) {
            throw new IllegalArgumentException("Incomplete OAuth response");
        }
        return new Result(access, refresh, Date.from(clock.instant().plusSeconds(seconds)), false, 0);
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
            return new Result(null, null, null, invalidGrant(e), retryAfter(e.getHeaders().getFirst("Retry-After")));
        } catch (TokenException | RuntimeException e) {
            // OAuth clients may include credentials in exception messages.
            return new Result(null, null, null, false, 0);
        }
    }

    private boolean invalidGrant(WebClientResponseException e) {
        if (e.getStatusCode().value() != 400 && e.getStatusCode().value() != 401) {
            return false;
        }
        try {
            return "invalid_grant".equals(mapper.readTree(e.getResponseBodyAsByteArray()).path("error").asText());
        } catch (java.io.IOException | RuntimeException ignored) {
            return false;
        }
    }

    private long retryAfter(String header) {
        if (header == null) return 0;
        try {
            return Math.min(Long.parseLong(header), Integer.MAX_VALUE);
        } catch (NumberFormatException ignored) {
            try {
                return Duration.between(clock.instant(), ZonedDateTime.parse(header,
                        DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toSeconds() + 1;
            } catch (java.time.DateTimeException invalid) {
                return 0;
            }
        }
    }
}
