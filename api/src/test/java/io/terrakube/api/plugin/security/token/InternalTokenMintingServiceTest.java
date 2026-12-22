package io.terrakube.api.plugin.security.token;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InternalTokenMintingServiceTest {

    private static final String SECRET = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private final InternalTokenMintingService service = new InternalTokenMintingService(SECRET, 5, 360);

    @Test
    void mintWorkspaceExecutorTokenIncludesScopedClaimsAndJti() {
        var minted = service.mintWorkspaceExecutorToken("org-1", "ws-1", "42", "step-uuid-1");

        Claims claims = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(SECRET)))
                .build()
                .parseSignedClaims(minted.token())
                .getPayload();

        assertThat(InternalTokenClassifier.classify(claims)).isEqualTo(InternalTokenType.WORKSPACE_EXECUTOR);
        assertThat(claims.getIssuer()).isEqualTo(InternalTokenClassifier.INTERNAL_ISSUER);
        assertThat(claims.getSubject()).isEqualTo(InternalTokenClassifier.SUBJECT_EXECUTOR);
        assertThat(claims.get("organizationId", String.class)).isEqualTo("org-1");
        assertThat(claims.get("workspaceId", String.class)).isEqualTo("ws-1");
        assertThat(claims.get("jobId", String.class)).isEqualTo("42");
        assertThat(claims.get("stepId", String.class)).isEqualTo("step-uuid-1");
        assertThat(claims.getId()).isEqualTo("42-step-uuid-1");
        assertThat(minted.expiresAtEpochSeconds()).isEqualTo(claims.getExpiration().toInstant().getEpochSecond());
    }

    @Test
    void mintExecutorServiceTokenOmitsWorkspaceIdAndUsesShortTtl() {
        var minted = service.mintExecutorServiceToken("org-1", "42", "step-uuid-1");

        Claims claims = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(SECRET)))
                .build()
                .parseSignedClaims(minted.token())
                .getPayload();

        assertThat(InternalTokenClassifier.classify(claims)).isEqualTo(InternalTokenType.EXECUTOR_SERVICE);
        assertThat(claims.containsKey("workspaceId")).isFalse();
        assertThat(claims.get("organizationId", String.class)).isEqualTo("org-1");
        assertThat(claims.get("jobId", String.class)).isEqualTo("42");
        assertThat(claims.get("stepId", String.class)).isEqualTo("step-uuid-1");
        assertThat(claims.getId()).isEqualTo("42-step-uuid-1");
        long ttlSeconds = claims.getExpiration().toInstant().getEpochSecond()
                - claims.getIssuedAt().toInstant().getEpochSecond();
        assertThat(ttlSeconds).isEqualTo(300L);
    }

    @Test
    void runnerPurposesHaveDistinctLifetimesWithinOriginalWindow() {
        long deadline = service.deadline(false);
        var parser = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(SECRET))).build();
        java.util.Map.of("registry", 900, "remote", 60, "script", 300, "state", 21600, "remote-state-read", 21600).forEach((purpose, seconds) -> {
            var minted = service.scoped(purpose, "org", "ws", "42", "step", deadline);
            var claims = parser.parseSignedClaims(minted.token()).getPayload();
            assertThat(claims.get("executorPurpose")).isEqualTo(purpose);
            long duration = minted.expiresAtEpochSeconds() - claims.getIssuedAt().toInstant().getEpochSecond();
            assertThat(duration).isBetween(seconds - 2L, seconds.longValue());
        });
        service.setRegistryMinutes(30);
        long now = java.time.Instant.now().getEpochSecond();
        assertThat(service.scoped("registry", "org", "ws", "42", "step", deadline).expiresAtEpochSeconds())
                .isBetween(now + 1800, now + 1802);
        assertThat(service.scoped("service", "org", null, "42", "step", now+20).expiresAtEpochSeconds())
                .isEqualTo(now+20);
    }

    @Test
    void mintRejectsMissingRequiredIdentifiers() {
        assertThatThrownBy(() -> service.mintWorkspaceExecutorToken("org-1", "", "42", "step-1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.mintWorkspaceExecutorToken("org-1", "ws-1", "42", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.mintExecutorServiceToken("org-1", "", "step-1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
