package io.terrakube.api.plugin.token.dynamic;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class JwksFailureTest {
    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lazyKmsFailureLogsSafeDetailsOncePerLookup(boolean retryable) {
        var kms = mock(KmsClient.class);
        String code = retryable ? "ServiceUnavailableException" : "AccessDeniedException";
        int status = retryable ? 503 : 403;
        var failure = KmsException.builder().statusCode(status)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code)
                        .errorMessage("sensitive-service-response").build())
                .message("sensitive-service-response").build();
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenThrow(failure);
        var controller = new JwksController(new DynamicCredentialsProperties());
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        controller.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms, ticks::get);
        var logger = (Logger) LoggerFactory.getLogger(AwsKmsDynamicCredentialSigner.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            for (int i = 0; i < 3; i++) {
                var response = controller.jwksEndpoint();
                assertThat(response.getStatusCode().value()).isEqualTo(retryable ? 503 : 500);
                assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(retryable ? "10" : null);
                assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
                assertThat(response.getBody()).isNull();
            }
            verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(retryable ? Level.WARN : Level.ERROR);
                assertThat(event.getFormattedMessage()).contains("GetPublicKey", code, "HTTP " + status)
                        .doesNotContain("sensitive-service-response");
                assertThat(event.getThrowableProxy()).isNull();
            });
            ticks.set(java.time.Duration.ofSeconds(10).toNanos());
            controller.jwksEndpoint();
            verify(kms, times(2)).getPublicKey(any(GetPublicKeyRequest.class));
            assertThat(logs.list).hasSize(2);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-pem-content!", "AA=="})
    void malformedPemReturnsPermanentFailureAndLogsWithoutKeyMaterial(String contents) throws Exception {
        Path pem = tempDir.resolve("public.pem");
        Files.writeString(pem, contents);
        var controller = new JwksController(new DynamicCredentialsProperties());
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        controller.signingProvider = new PemDynamicCredentialSigner(pem.toString(), "", ticks::get);
        var logger = (Logger) LoggerFactory.getLogger(PemDynamicCredentialSigner.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var calls = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
                for (int i = 0; i < 32; i++) {
                    calls.add(() -> {
                        var response = controller.jwksEndpoint();
                        assertThat(response.getStatusCode().value()).isEqualTo(500);
                        assertThat(response.getHeaders().getFirst("Retry-After")).isNull();
                        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
                        assertThat(response.getBody()).isNull();
                        return null;
                    });
                }
                for (var result : workers.invokeAll(calls)) {
                    result.get();
                }
            }
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).contains("check the PEM format and RSA key")
                        .doesNotContain(contents, pem.toString());
                assertThat(event.getThrowableProxy()).isNull();
            });
            ticks.set(java.time.Duration.ofSeconds(10).toNanos());
            assertThat(controller.jwksEndpoint().getStatusCode().value()).isEqualTo(500);
            assertThat(logs.list).hasSize(2);
            writeValidPublicKey(pem);
            // Repair does not cause a request burst to bypass the current failure cache.
            assertThat(controller.jwksEndpoint().getStatusCode().value()).isEqualTo(500);
            assertThat(logs.list).hasSize(2);
            ticks.set(java.time.Duration.ofSeconds(20).toNanos());
            var recovered = controller.jwksEndpoint();
            assertThat(recovered.getStatusCode().value()).isEqualTo(200);
            assertThat(recovered.getBody().getKeys()).hasSize(1);
            assertThat(logs.list).hasSize(2);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }
    @Test
    void unreadablePemFailuresShareTheirWarningAndCanRecover() throws Exception {
        Path pem = tempDir.resolve("missing.pem");
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        var provider = new PemDynamicCredentialSigner(pem.toString(), "", ticks::get);
        var logger = (Logger) LoggerFactory.getLogger(PemDynamicCredentialSigner.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var calls = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
                for (int i = 0; i < 32; i++) {
                    calls.add(() -> {
                        assertThat(provider.publicKey()).isNull();
                        return null;
                    });
                }
                for (var result : workers.invokeAll(calls)) {
                    result.get();
                }
            }
            assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
            ticks.set(java.time.Duration.ofSeconds(10).toNanos());
            assertThat(provider.publicKey()).isNull();
            assertThat(logs.list).hasSize(2);
            writeValidPublicKey(pem);
            ticks.set(java.time.Duration.ofSeconds(20).toNanos());
            assertThat(provider.publicKey()).isNotNull();
            assertThat(logs.list).hasSize(2);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void timedOutAndInterruptedJwksWaitersDoNotLogButTheLookupFailureDoes() throws Exception {
        var kms = mock(KmsClient.class);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            throw KmsException.builder().statusCode(503).build();
        });
        var controller = new JwksController(new DynamicCredentialsProperties());
        controller.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms);
        var logger = (Logger) LoggerFactory.getLogger(AwsKmsDynamicCredentialSigner.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var lookup = workers.submit(controller::jwksEndpoint);
            try {
                assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                Thread.currentThread().interrupt();
                try {
                    assertThat(controller.jwksEndpoint().getStatusCode().value()).isEqualTo(503);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                } finally {
                    Thread.interrupted();
                }
                var calls = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
                for (int i = 0; i < 8; i++) {
                    calls.add(() -> {
                        var response = controller.jwksEndpoint();
                        assertThat(response.getStatusCode().value()).isEqualTo(503);
                        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("10");
                        return null;
                    });
                }
                for (var result : workers.invokeAll(calls, 5, java.util.concurrent.TimeUnit.SECONDS)) {
                    result.get();
                }
                assertThat(logs.list).isEmpty();
            } finally {
                release.countDown();
            }
            assertThat(lookup.get(2, java.util.concurrent.TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(503);
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("AWS KMS public key lookup failed");
                assertThat(event.getThrowableProxy()).isNull();
            });
            verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
        } finally {
            release.countDown();
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static void writeValidPublicKey(Path path) throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        Files.writeString(path, "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n");
    }

}
