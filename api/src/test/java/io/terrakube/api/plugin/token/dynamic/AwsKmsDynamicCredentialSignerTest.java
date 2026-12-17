package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.SignedJWT;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse;
import software.amazon.awssdk.services.kms.model.MessageType;
import software.amazon.awssdk.services.kms.model.SignRequest;
import software.amazon.awssdk.services.kms.model.SignResponse;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

import java.security.KeyPairGenerator;
import java.security.KeyPair;
import java.io.IOException;
import java.util.stream.Stream;
import java.security.Signature;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

class AwsKmsDynamicCredentialSignerTest {

    private static KeyPair keys;

    @BeforeAll
    static void generateKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    private static KmsClient kmsWithPublicKey() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenReturn(GetPublicKeyResponse.builder()
                .publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512).build());
        return kms;
    }

    @Test
    void workloadTokenVerifiesAgainstPublishedKmsKey() throws Exception {
        String keyArn = "arn:aws:kms:us-east-1:123456789012:key/12345678-1234-1234-1234-123456789012";
        var algorithm = SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512;
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(invocation -> {
            GetPublicKeyRequest request = invocation.getArgument(0);
            assertThat(request.keyId()).isEqualTo(keyArn);
            return GetPublicKeyResponse.builder()
                    .publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                    .signingAlgorithms(algorithm)
                    .build();
        });
        when(kms.sign(any(SignRequest.class))).thenAnswer(invocation -> {
            SignRequest request = invocation.getArgument(0);
            assertThat(request.keyId()).isEqualTo(keyArn);
            assertThat(request.signingAlgorithm()).isEqualTo(algorithm);
            assertThat(request.messageType()).isEqualTo(MessageType.DIGEST);
            // KMS signs the SHA-512 digest with its PKCS#1 DigestInfo prefix.
            var signature = Signature.getInstance("NONEwithRSA");
            signature.initSign(keys.getPrivate());
            signature.update(HexFormat.of().parseHex("3051300d060960864801650304020305000440"));
            signature.update(request.message().asByteArray());
            return SignResponse.builder().signature(SdkBytes.fromByteArray(signature.sign())).build();
        });

        var provider = new AwsKmsDynamicCredentialSigner(keyArn, kms);
        var service = new DynamicCredentialsService(new DynamicCredentialsProperties());
        service.signingProvider = provider;
        service.hostname = "tf.example.com";
        service.properties.setHostname("");
        service.properties.setKid("test-key");
        service.properties.setTtl(30);
        var jwks = new JwksController(new DynamicCredentialsProperties());
        jwks.signingProvider = provider;
        jwks.properties.setKid(service.properties.getKid());

        var organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("platform");
        var workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("demo");
        var job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);

        var env = new HashMap<String, String>();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE", "true");
        env.put("ENABLE_AWS_SESSION_TAGS", "true");
        env.put("WORKLOAD_IDENTITY_AUDIENCE_AWS", "sts.amazonaws.com");
        var jwt = SignedJWT.parse(service.generateDynamicCredentialsAws(job, env, "plan").get("TERRAKUBE_AWS_CREDENTIALS_FILE"));
        var publishedKey = jwks.jwksEndpoint().getBody().getKeys().getFirst();
        var rsa = new RSAKey.Builder(new Base64URL(publishedKey.getN()), new Base64URL(publishedKey.getE())).build();

        assertThat(jwt.verify(new RSASSAVerifier(rsa))).isTrue();
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(publishedKey.getKid());
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo(publishedKey.getAlg());
        assertThat(jwt.getJWTClaimsSet().getAudience()).containsExactly("sts.amazonaws.com");
        assertThat(jwt.getJWTClaimsSet().getSubject()).isEqualTo("organization:platform:workspace:demo:run_phase:plan");
        assertThat(jwt.getJWTClaimsSet().getStringClaim("terrakube_run_phase")).isEqualTo("plan");
        assertThat(jwt.getJWTClaimsSet().getJSONObjectClaim("https://aws.amazon.com/tags")).containsKey("principal_tags");
        assertThat(jwt.getJWTClaimsSet().getExpirationTime().getTime()
                - jwt.getJWTClaimsSet().getIssueTime().getTime()).isEqualTo(30 * 60 * 1000);
        jwks.jwksEndpoint();
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "alias/workload", "not-an-arn",
            "arn:aws:kms:us-east-1:123456789012:alias/workload",
            "arn:aws:s3:us-east-1:123456789012:key/workload"})
    void rejectsAnythingOtherThanAKmsKeyArn(String keyArn) {
        assertThatThrownBy(() -> new AwsKmsDynamicCredentialSigner(keyArn))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("KMS key ARN");
    }

    @Test
    void rejectsOtherJwtAlgorithmsBeforeCallingKms() {
        KmsClient kms = kmsWithPublicKey();
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS256), new byte[0]))
                .isInstanceOf(JOSEException.class).hasMessageContaining("only supports RS512");
        verify(kms, never()).sign(any(SignRequest.class));
    }

    @Test
    void rejectsKeysThatDoNotSupportRs512() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenReturn(GetPublicKeyResponse.builder()
                .signingAlgorithms(SigningAlgorithmSpec.ECDSA_SHA_256).build());
        assertThatThrownBy(() -> new AwsKmsDynamicCredentialSigner("key", kms).publicKey())
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("does not support RS512");
    }

    @Test
    void rejectsMalformedPublicKey() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenReturn(GetPublicKeyResponse.builder()
                .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512)
                .publicKey(SdkBytes.fromUtf8String("invalid key")).build());
        assertThatThrownBy(() -> new AwsKmsDynamicCredentialSigner("key", kms).publicKey())
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("Could not load");
    }

    @ParameterizedTest
    @MethodSource("signingFailures")
    void kmsFailureStopsCredentialGenerationAndPreservesRetryClassification(SdkException failure, boolean retryable) {
        KmsClient kms = kmsWithPublicKey();
        when(kms.sign(any(SignRequest.class))).thenThrow(failure);
        var service = new DynamicCredentialsService(new DynamicCredentialsProperties());
        service.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms);
        service.hostname = "tf.example.com";
        service.properties.setHostname("");
        service.properties.setKid("test-key");
        service.properties.setTtl(30);
        var organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("platform");
        var workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("demo");
        var job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        var env = new HashMap<String, String>();
        env.put("WORKLOAD_IDENTITY_AUDIENCE_AWS", "sts.amazonaws.com");

        assertThatThrownBy(() -> service.generateDynamicCredentialsAws(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageStartingWith("AWS KMS Sign failed (").hasCause(failure)
                .satisfies(error -> assertThat(((DynamicCredentialsException) error).isRetryable()).isEqualTo(retryable));
        assertThat(env).doesNotContainKey("TERRAKUBE_AWS_CREDENTIALS_FILE");
    }

    static Stream<Arguments> signingFailures() {
        return Stream.of(
                Arguments.of(kmsFailure(400, "ThrottlingException"), true),
                Arguments.of(kmsFailure(429, "TooManyRequestsException"), true),
                Arguments.of(kmsFailure(500, "KMSInternalException"), true),
                Arguments.of(kmsFailure(503, "ServiceUnavailableException"), true),
                Arguments.of(ApiCallTimeoutException.create(10_000), true),
                Arguments.of(ApiCallAttemptTimeoutException.create(3_000), true),
                Arguments.of(SdkClientException.create("network unavailable", new IOException("connection reset")), true),
                Arguments.of(kmsFailure(403, "AccessDeniedException"), false),
                Arguments.of(kmsFailure(400, "DisabledException"), false),
                Arguments.of(kmsFailure(400, "InvalidKeyUsageException"), false),
                Arguments.of(kmsFailure(400, "NotFoundException"), false),
                Arguments.of(SdkClientException.create("missing AWS credentials"), false));
    }

    private static SdkException kmsFailure(int status, String code) {
        var builder = KmsException.builder();
        builder.statusCode(status);
        builder.awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build());
        return builder.build();
    }

    @ParameterizedTest
    @MethodSource("signingFailures")
    void keyLookupFailuresAreCachedAndRecoverWithoutRestart(SdkException failure, boolean retryable) {
        KmsClient kms = mock(KmsClient.class);
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        var response = GetPublicKeyResponse.builder()
                .publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512).build();
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenThrow(failure).thenReturn(response);
        var provider = new AwsKmsDynamicCredentialSigner("key", kms, ticks::get);
        org.mockito.Mockito.verifyNoInteractions(kms);
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[0]))
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageStartingWith("AWS KMS GetPublicKey failed (").hasCause(failure)
                    .satisfies(error -> assertThat(((DynamicCredentialsException) error).isRetryable()).isEqualTo(retryable));
        }
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
        verify(kms, never()).sign(any(SignRequest.class));
        ticks.set(java.time.Duration.ofSeconds(10).toNanos());
        assertThat(provider.publicKey()).isEqualTo(keys.getPublic());
        verify(kms, times(2)).getPublicKey(any(GetPublicKeyRequest.class));
        verify(kms, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentJwksRequestsShareTheLookupAndCacheItsResult(boolean denied) throws Exception {
        KmsClient kms = mock(KmsClient.class);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            if (denied) {
                throw kmsFailure(403, "AccessDeniedException");
            }
            return GetPublicKeyResponse.builder().publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                    .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512).build();
        });
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        var jwks = new JwksController(new DynamicCredentialsProperties());
        jwks.signingProvider = provider;
        jwks.properties.setKid("test-key");
        var expectedStatus = denied ? org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR
                : org.springframework.http.HttpStatus.OK;
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(jwks::jwksEndpoint);
            try {
                assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var concurrent = workers.submit(jwks::jwksEndpoint);
                assertThatThrownBy(() -> concurrent.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                assertThat(first.get(2, java.util.concurrent.TimeUnit.SECONDS).getStatusCode()).isEqualTo(expectedStatus);
                assertThat(concurrent.get(2, java.util.concurrent.TimeUnit.SECONDS).getStatusCode()).isEqualTo(expectedStatus);
            } finally {
                release.countDown();
            }
            var calls = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int i = 0; i < 32; i++) {
                calls.add(() -> {
                    var result = jwks.jwksEndpoint();
                    assertThat(result.getStatusCode()).isEqualTo(expectedStatus);
                    if (denied) {
                        assertThat(result.getHeaders().getFirst("Retry-After")).isNull();
                        assertThat(result.getHeaders().getCacheControl()).isEqualTo("no-store");
                        assertThat(result.getBody()).isNull();
                    } else {
                        assertThat(result.getBody().getKeys().getFirst().getKid()).isEqualTo("test-key");
                    }
                    return null;
                });
            }
            for (var result : workers.invokeAll(calls)) {
                result.get();
            }
        }
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @Test
    void jwksRecoversAfterTheFailureCacheExpires() {
        KmsClient kms = mock(KmsClient.class);
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenThrow(kmsFailure(429, "ThrottlingException"))
                .thenReturn(GetPublicKeyResponse.builder().publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                        .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512).build());
        var jwks = new JwksController(new DynamicCredentialsProperties());
        jwks.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms, ticks::get);
        jwks.properties.setKid("test-key");
        assertThat(jwks.jwksEndpoint().getStatusCode().value()).isEqualTo(503);
        assertThat(jwks.jwksEndpoint().getStatusCode().value()).isEqualTo(503);
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
        ticks.set(java.time.Duration.ofSeconds(10).toNanos());
        var recovered = jwks.jwksEndpoint();
        assertThat(recovered.getStatusCode().value()).isEqualTo(200);
        assertThat(recovered.getBody().getKeys().getFirst().getKid()).isEqualTo("test-key");
        assertThat(recovered.getHeaders().getFirst("Retry-After")).isNull();
        verify(kms, times(2)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signingSharesAnInFlightLookupAndItsResult(boolean denied) throws Exception {
        KmsClient kms = kmsWithPublicKey();
        var response = kms.getPublicKey(GetPublicKeyRequest.builder().build());
        org.mockito.Mockito.clearInvocations(kms);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var signingStarted = new java.util.concurrent.CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            if (denied) {
                throw kmsFailure(403, "AccessDeniedException");
            }
            return response;
        });
        when(kms.sign(any(SignRequest.class))).thenReturn(SignResponse.builder()
                .signature(SdkBytes.fromUtf8String("signature")).build());
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var lookup = workers.submit(() -> {
                if (denied) {
                    assertThatThrownBy(provider::publicKey).hasMessageContaining("AccessDeniedException");
                } else {
                    assertThat(provider.publicKey()).isEqualTo(keys.getPublic());
                }
            });
            try {
                assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var signing = workers.submit(() -> {
                    signingStarted.countDown();
                    return provider.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[0]);
                });
                assertThat(signingStarted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> signing.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                lookup.get(2, java.util.concurrent.TimeUnit.SECONDS);
                if (denied) {
                    assertThatThrownBy(() -> signing.get(2, java.util.concurrent.TimeUnit.SECONDS))
                            .cause().isInstanceOf(DynamicCredentialsException.class)
                            .hasMessageContaining("AccessDeniedException")
                            .satisfies(error -> assertThat(((DynamicCredentialsException) error).isRetryable()).isFalse());
                    verify(kms, never()).sign(any(SignRequest.class));
                } else {
                    assertThat(signing.get(2, java.util.concurrent.TimeUnit.SECONDS))
                            .isEqualTo(Base64URL.encode("signature"));
                    verify(kms).sign(any(SignRequest.class));
                }
            } finally {
                release.countDown();
            }
        }
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signingAndJwksWaitsAreBoundedWhileWarmUpIsStalled(boolean jwksRequest) throws Exception {
        KmsClient kms = kmsWithPublicKey();
        var response = kms.getPublicKey(GetPublicKeyRequest.builder().build());
        org.mockito.Mockito.clearInvocations(kms);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return response;
        });
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        provider.warmUp();
        try {
            assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            if (jwksRequest) {
                var jwks = new JwksController(new DynamicCredentialsProperties());
                jwks.signingProvider = provider;
                var responseEntity = jwks.jwksEndpoint();
                assertThat(responseEntity.getStatusCode().value()).isEqualTo(503);
                assertThat(responseEntity.getHeaders().getFirst("Retry-After")).isEqualTo("10");
            } else {
                assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[0]))
                        .isInstanceOf(DynamicCredentialsException.class)
                        .hasMessageContaining("Timed out waiting")
                        .satisfies(error -> assertThat(((DynamicCredentialsException) error).isRetryable()).isTrue());
            }
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start))
                    .isBetween(java.time.Duration.ofMillis(2500), java.time.Duration.ofSeconds(5));
            verify(kms, never()).sign(any(SignRequest.class));
            verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
        } finally {
            release.countDown();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).ignoreException(DynamicCredentialsException.class)
                    .untilAsserted(() -> assertThat(provider.publicKey()).isEqualTo(keys.getPublic()));
            provider.close();
        }
    }

    @Test
    void interruptedSigningWaitPreservesInterruptStatus() throws Exception {
        KmsClient kms = kmsWithPublicKey();
        var response = kms.getPublicKey(GetPublicKeyRequest.builder().build());
        org.mockito.Mockito.clearInvocations(kms);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            release.await();
            return response;
        });
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        provider.warmUp();
        try {
            assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[0]))
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageContaining("Interrupted while waiting");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(kms, never()).sign(any(SignRequest.class));
        } finally {
            Thread.interrupted();
            release.countDown();
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).ignoreException(DynamicCredentialsException.class)
                    .untilAsserted(() -> assertThat(provider.publicKey()).isEqualTo(keys.getPublic()));
            provider.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1", "ap-southeast-2"})
    void realClientUsesTheKeyArnRegionAndBoundedTimeouts(String region) {
        try (var client = AwsKmsDynamicCredentialSigner.createClient(
                "arn:aws:kms:" + region + ":123456789012:key/12345678-1234-1234-1234-123456789012")) {
            assertThat(client.serviceClientConfiguration().region().id()).isEqualTo(region);
            var config = client.serviceClientConfiguration().overrideConfiguration();
            assertThat(config.apiCallTimeout()).contains(java.time.Duration.ofSeconds(10));
            assertThat(config.apiCallAttemptTimeout()).contains(java.time.Duration.ofSeconds(3));
        }
    }

    @Test
    void kmsDiagnosticsIncludeCodeAndStatusWithoutServiceMessage() {
        KmsClient kms = kmsWithPublicKey();
        var builder = KmsException.builder();
        builder.statusCode(400);
        builder.message("secret token or request body");
        builder.awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException")
                .errorMessage("secret token or request body").build());
        when(kms.sign(any(SignRequest.class))).thenThrow(builder.build());
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[0]))
                .hasMessage("AWS KMS Sign failed (ThrottlingException; HTTP 400)");
    }

    @Test
    void jwksNeverCallsKmsAfterLoadingKeyEvenIfKmsBecomesUnavailable() throws Exception {
        KmsClient kms = kmsWithPublicKey();
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        provider.publicKey();
        verify(kms).getPublicKey(any(GetPublicKeyRequest.class));
        when(kms.getPublicKey(any(GetPublicKeyRequest.class)))
                .thenThrow(kmsFailure(429, "ThrottlingException"));
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = new java.util.ArrayList<java.util.concurrent.Callable<String>>();
            for (int i = 0; i < 32; i++) {
                calls.add(() -> {
                    var jwks = new JwksController(new DynamicCredentialsProperties());
                    jwks.signingProvider = provider;
                    jwks.properties.setKid("test-key");
                    return jwks.jwksEndpoint().getBody().getKeys().getFirst().getKid();
                });
            }
            for (var result : workers.invokeAll(calls)) {
                assertThat(result.get()).isEqualTo("test-key");
            }
        }
        verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @Test
    void closesTheKmsClient() {
        KmsClient kms = kmsWithPublicKey();
        new AwsKmsDynamicCredentialSigner("key", kms).close();
        verify(kms).close();
    }

}
