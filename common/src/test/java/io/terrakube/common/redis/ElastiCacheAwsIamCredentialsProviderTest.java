package io.terrakube.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.RedisCredentials;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.auth.signer.params.Aws4PresignerParams;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.regions.Region;

class ElastiCacheAwsIamCredentialsProviderTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-11-29T12:00:00Z");

    @Test
    void generatesProvisionedElastiCacheSigV4TokenMatchingOfficialPresigner() {
        AwsSessionCredentials sessionCreds = AwsSessionCredentials.create(
                "ASIAIOSFODNN7EXAMPLE",
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
                "FwoGZXIvYXdzEBYaDExampleSessionToken");
        Clock fixedClock = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

        ElastiCacheAwsIamCredentialsProvider provider = new ElastiCacheAwsIamCredentialsProvider(
                "terrakube-iam-user",
                "terrakube-redis-rg",
                Region.US_EAST_1,
                false,
                StaticCredentialsProvider.create(sessionCreds),
                fixedClock,
                false);

        RedisCredentials redisCreds = provider.get();
        String token = new String(redisCreds.getPassword());

        assertThat(redisCreds.getUser()).isEqualTo("terrakube-iam-user");
        assertThat(token).startsWith("terrakube-redis-rg/?");
        assertThat(token).doesNotContain("http://");
        assertThat(token).contains("Action=connect");
        assertThat(token).contains("User=terrakube-iam-user");
        assertThat(token).doesNotContain("ResourceType=ServerlessCache");
        assertThat(token).contains("X-Amz-Algorithm=AWS4-HMAC-SHA256");
        assertThat(token).contains("X-Amz-Expires=900");
        assertThat(token).contains("X-Amz-SignedHeaders=host");
        assertThat(token).contains("X-Amz-Security-Token=");
        assertThat(token).contains("X-Amz-Signature=");

        // Cross-check exact SigV4 signature against Aws4Signer.presign (used in AWS's official ElastiCache docs).
        @SuppressWarnings("deprecation")
        String legacyToken = legacyPresign(sessionCreds, "terrakube-iam-user", "terrakube-redis-rg",
                Region.US_EAST_1, false, fixedClock);
        assertThat(extractParam(token, "X-Amz-Signature"))
                .isEqualTo(extractParam(legacyToken, "X-Amz-Signature"));
    }

    @Test
    void generatesServerlessElastiCacheSigV4TokenWithResourceTypeParameter() {
        AwsBasicCredentials basicCreds = AwsBasicCredentials.create(
                "AKIAIOSFODNN7EXAMPLE",
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY");
        Clock fixedClock = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

        ElastiCacheAwsIamCredentialsProvider provider = new ElastiCacheAwsIamCredentialsProvider(
                "terrakube-iam-user",
                "terrakube-serverless",
                Region.EU_WEST_1,
                true,
                StaticCredentialsProvider.create(basicCreds),
                fixedClock,
                false);

        String token = new String(provider.get().getPassword());

        assertThat(token).startsWith("terrakube-serverless/?");
        assertThat(token).contains("Action=connect");
        assertThat(token).contains("User=terrakube-iam-user");
        assertThat(token).contains("ResourceType=ServerlessCache");
        assertThat(token).contains("eu-west-1%2Felasticache%2Faws4_request");

        @SuppressWarnings("deprecation")
        String legacyToken = legacyPresign(basicCreds, "terrakube-iam-user", "terrakube-serverless",
                Region.EU_WEST_1, true, fixedClock);
        assertThat(extractParam(token, "X-Amz-Signature"))
                .isEqualTo(extractParam(legacyToken, "X-Amz-Signature"));
    }

    @Test
    void cachesTokenUntilRefreshIntervalThenRegenerates() {
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        AtomicInteger resolveCount = new AtomicInteger();

        ElastiCacheAwsIamCredentialsProvider provider = new ElastiCacheAwsIamCredentialsProvider(
                "terrakube-user",
                "terrakube-rg",
                Region.US_EAST_1,
                false,
                () -> {
                    int n = resolveCount.incrementAndGet();
                    return AwsBasicCredentials.create("AKIA" + n, "SECRET" + n);
                },
                clock,
                false);

        RedisCredentials first = provider.get();
        clock.advance(Duration.ofMinutes(4));
        RedisCredentials second = provider.get();
        assertThat(second).isSameAs(first);
        assertThat(resolveCount).hasValue(1);

        clock.advance(Duration.ofMinutes(2));
        RedisCredentials third = provider.get();
        assertThat(third).isNotSameAs(first);
        assertThat(resolveCount).hasValue(2);
    }

    @Test
    void respectsUnderlyingTemporaryCredentialExpirationTime() {
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        AtomicInteger resolveCount = new AtomicInteger();

        ElastiCacheAwsIamCredentialsProvider provider = new ElastiCacheAwsIamCredentialsProvider(
                "terrakube-user",
                "terrakube-rg",
                Region.US_EAST_1,
                false,
                () -> {
                    int n = resolveCount.incrementAndGet();
                    return AwsSessionCredentials.builder()
                            .accessKeyId("ASIA" + n)
                            .secretAccessKey("SECRET" + n)
                            .sessionToken("TOKEN" + n)
                            .expirationTime(clock.instant().plus(Duration.ofMinutes(3)))
                            .build();
                },
                clock,
                false);

        RedisCredentials first = provider.get();
        // Credentials expire in 3 minutes; with 1-minute safety margin, token cache must expire at +2m.
        clock.advance(Duration.ofSeconds(90));
        assertThat(provider.get()).isSameAs(first);
        assertThat(resolveCount).hasValue(1);

        clock.advance(Duration.ofSeconds(60));
        RedisCredentials refreshed = provider.get();
        assertThat(refreshed).isNotSameAs(first);
        assertThat(resolveCount).hasValue(2);
    }

    @Test
    void resolveRegionUsesConfiguredValueOrFallsBackToDefaultChain() {
        assertThat(ElastiCacheAwsIamCredentialsProvider.resolveRegion(" ap-southeast-1 ", () -> Region.US_EAST_1))
                .isEqualTo(Region.AP_SOUTHEAST_1);
        assertThat(ElastiCacheAwsIamCredentialsProvider.resolveRegion("", () -> Region.US_WEST_2))
                .isEqualTo(Region.US_WEST_2);
        assertThatThrownBy(() -> ElastiCacheAwsIamCredentialsProvider.resolveRegion(null, () -> {
            throw SdkClientException.create("Unable to load region");
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TerrakubeRedisAwsRegion")
                .hasMessageContaining("AWS_REGION");
    }

    @SuppressWarnings("deprecation")
    private static String legacyPresign(
            AwsCredentials credentials,
            String username,
            String cacheName,
            Region region,
            boolean serverless,
            Clock clock) {
        SdkHttpFullRequest.Builder builder = SdkHttpFullRequest.builder()
                .method(SdkHttpMethod.GET)
                .protocol("http")
                .host(cacheName)
                .encodedPath("/")
                .putRawQueryParameter("Action", "connect")
                .putRawQueryParameter("User", username);
        if (serverless) {
            builder.putRawQueryParameter("ResourceType", "ServerlessCache");
        }
        Aws4PresignerParams params = Aws4PresignerParams.builder()
                .awsCredentials(credentials)
                .signingName("elasticache")
                .signingRegion(region)
                .signingClockOverride(clock)
                .expirationTime(clock.instant().plus(Duration.ofSeconds(900)))
                .build();
        return Aws4Signer.create().presign(builder.build(), params).getUri().toString().replaceFirst("^http://", "");
    }

    private static String extractParam(String token, String key) {
        String query = token.substring(token.indexOf('?') + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return pair.substring(eq + 1);
            }
        }
        return Optional.<String>empty().orElseThrow();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            this.current = this.current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
