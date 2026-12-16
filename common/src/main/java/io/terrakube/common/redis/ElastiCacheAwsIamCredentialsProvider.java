package io.terrakube.common.redis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.DefaultRedisCredentials;
import redis.clients.jedis.RedisCredentials;
import redis.clients.jedis.RedisCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignRequest;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.utils.SdkAutoCloseable;

/**
 * Dynamic {@link RedisCredentialsProvider} for Amazon ElastiCache (Redis OSS / Valkey) IAM authentication.
 *
 * <p>Generates short-lived SigV4 pre-signed authentication tokens ({@code Action=connect}) using AWS SDK v2's
 * {@link DefaultCredentialsProvider}, which natively supports EKS IRSA, EKS Pod Identity, ECS task roles,
 * EC2 IMDSv2, environment variables, and profiles. Supports both provisioned replication groups and
 * ElastiCache Serverless caches ({@code ResourceType=ServerlessCache}).
 */
public final class ElastiCacheAwsIamCredentialsProvider implements RedisCredentialsProvider, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ElastiCacheAwsIamCredentialsProvider.class);

    static final String SERVICE_NAME = "elasticache";
    static final String REQUEST_PROTOCOL = "http";
    static final String REQUEST_PROTOCOL_PREFIX = REQUEST_PROTOCOL + "://";
    static final String ACTION_NAME = "connect";
    static final String SERVERLESS_RESOURCE_TYPE = "ServerlessCache";
    static final Duration TOKEN_EXPIRY_DURATION = Duration.ofSeconds(900);
    static final Duration TOKEN_REFRESH_INTERVAL = Duration.ofMinutes(5);
    static final Duration CREDENTIAL_EXPIRY_SAFETY_MARGIN = Duration.ofMinutes(1);

    private final String username;
    private final String cacheName;
    private final Region region;
    private final boolean serverless;
    private final AwsCredentialsProvider awsCredentialsProvider;
    private final AwsV4HttpSigner signer;
    private final Clock clock;
    private final boolean ownsCredentialsProvider;

    private RedisCredentials cachedCredentials;
    private Instant cachedUntil = Instant.EPOCH;

    public static ElastiCacheAwsIamCredentialsProvider create(
            String username, String cacheName, String configuredRegion, boolean serverless) {
        Region resolvedRegion = resolveRegion(configuredRegion);
        AwsCredentialsProvider credentialsProvider = DefaultCredentialsProvider.builder().build();
        return new ElastiCacheAwsIamCredentialsProvider(
                username, cacheName, resolvedRegion, serverless, credentialsProvider, Clock.systemUTC(), true);
    }

    ElastiCacheAwsIamCredentialsProvider(
            String username,
            String cacheName,
            Region region,
            boolean serverless,
            AwsCredentialsProvider awsCredentialsProvider,
            Clock clock,
            boolean ownsCredentialsProvider) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("ElastiCache IAM username must not be blank");
        }
        if (cacheName == null || cacheName.isBlank()) {
            throw new IllegalArgumentException("ElastiCache cache/replication group name must not be blank");
        }
        this.username = username.trim();
        this.cacheName = cacheName.trim();
        this.region = Objects.requireNonNull(region, "region must not be null");
        this.serverless = serverless;
        this.awsCredentialsProvider = Objects.requireNonNull(awsCredentialsProvider, "awsCredentialsProvider must not be null");
        this.signer = AwsV4HttpSigner.create();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.ownsCredentialsProvider = ownsCredentialsProvider;
    }

    static Region resolveRegion(String configuredRegion) {
        return resolveRegion(configuredRegion, () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
    }

    static Region resolveRegion(String configuredRegion, Supplier<Region> defaultRegionSupplier) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion.trim());
        }
        try {
            Region resolved = defaultRegionSupplier.get();
            if (resolved == null) {
                throw new IllegalStateException(
                        "No AWS region configured for Redis IAM authentication and none could be resolved from "
                                + "the environment. Set TerrakubeRedisAwsRegion or AWS_REGION");
            }
            log.info("No Redis AWS region configured, resolved region {} from default AWS region provider chain", resolved);
            return resolved;
        } catch (SdkClientException e) {
            throw new IllegalStateException(
                    "No AWS region configured for Redis IAM authentication and none could be resolved from "
                            + "the environment. Set TerrakubeRedisAwsRegion or AWS_REGION",
                    e);
        }
    }

    public String getUsername() {
        return username;
    }

    public String getCacheName() {
        return cacheName;
    }

    public Region getRegion() {
        return region;
    }

    public boolean isServerless() {
        return serverless;
    }

    @Override
    public synchronized RedisCredentials get() {
        Instant now = clock.instant();
        if (cachedCredentials != null && now.isBefore(cachedUntil)) {
            return cachedCredentials;
        }

        AwsCredentials awsCredentials = awsCredentialsProvider.resolveCredentials();
        String token = generateAuthToken(awsCredentials);
        cachedCredentials = new DefaultRedisCredentials(username, token);
        cachedUntil = computeCacheExpiry(now, awsCredentials.expirationTime());
        log.debug("Generated ElastiCache IAM authentication token for user '{}' on cache '{}' (region {}, serverless={})",
                username, cacheName, region, serverless);
        return cachedCredentials;
    }

    String generateAuthToken(AwsCredentials credentials) {
        SdkHttpFullRequest.Builder requestBuilder = SdkHttpFullRequest.builder()
                .method(SdkHttpMethod.GET)
                .protocol(REQUEST_PROTOCOL)
                .host(cacheName)
                .encodedPath("/")
                .putRawQueryParameter("Action", ACTION_NAME)
                .putRawQueryParameter("User", username);
        if (serverless) {
            requestBuilder.putRawQueryParameter("ResourceType", SERVERLESS_RESOURCE_TYPE);
        }
        SdkHttpFullRequest request = requestBuilder.build();

        SignedRequest signedRequest = signer.sign(SignRequest.builder(credentials)
                .request(request)
                .putProperty(AwsV4FamilyHttpSigner.SERVICE_SIGNING_NAME, SERVICE_NAME)
                .putProperty(AwsV4HttpSigner.REGION_NAME, region.id())
                .putProperty(AwsV4FamilyHttpSigner.AUTH_LOCATION, AwsV4FamilyHttpSigner.AuthLocation.QUERY_STRING)
                .putProperty(AwsV4FamilyHttpSigner.EXPIRATION_DURATION, TOKEN_EXPIRY_DURATION)
                .putProperty(HttpSigner.SIGNING_CLOCK, clock)
                .build());

        String signedUri = signedRequest.request().getUri().toString();
        if (signedUri.regionMatches(true, 0, REQUEST_PROTOCOL_PREFIX, 0, REQUEST_PROTOCOL_PREFIX.length())) {
            return signedUri.substring(REQUEST_PROTOCOL_PREFIX.length());
        }
        return signedUri;
    }

    private Instant computeCacheExpiry(Instant now, Optional<Instant> credentialExpiration) {
        Instant defaultExpiry = now.plus(TOKEN_REFRESH_INTERVAL);
        if (credentialExpiration.isEmpty()) {
            return defaultExpiry;
        }
        Instant safeCredentialExpiry = credentialExpiration.get().minus(CREDENTIAL_EXPIRY_SAFETY_MARGIN);
        if (safeCredentialExpiry.isBefore(now)) {
            return now;
        }
        return safeCredentialExpiry.isBefore(defaultExpiry) ? safeCredentialExpiry : defaultExpiry;
    }

    @Override
    public void cleanUp() {
        close();
    }

    @Override
    public void close() {
        if (ownsCredentialsProvider && awsCredentialsProvider instanceof SdkAutoCloseable closeable) {
            closeable.close();
        }
    }
}
