package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.impl.BaseJWSProvider;
import com.nimbusds.jose.util.Base64URL;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import software.amazon.awssdk.arns.Arn;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.MessageType;
import software.amazon.awssdk.services.kms.model.SignRequest;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

@Slf4j
public class AwsKmsDynamicCredentialSigner extends BaseJWSProvider implements DynamicCredentialSigner, JWSSigner {

    private static final SigningAlgorithmSpec KMS_ALGORITHM = SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512;
    private static final long FAILURE_CACHE_NANOS = Duration.ofSeconds(10).toNanos();
    private static final long KEY_LOOKUP_WAIT_SECONDS = 3;

    private final String keyArn;
    private final KmsClient kmsClient;
    private final LongSupplier nanoTime;
    private final ReentrantLock publicKeyLock = new ReentrantLock();
    private volatile RSAPublicKey publicKey;
    private volatile KeyLookupFailure publicKeyFailure;
    private Thread warmUpThread;
    private boolean closed;

    private record KeyLookupFailure(DynamicCredentialsException exception, long recordedAt) {}

    public AwsKmsDynamicCredentialSigner(String keyArn) {
        this(keyArn, createClient(keyArn));
    }

    AwsKmsDynamicCredentialSigner(String keyArn, KmsClient kmsClient) {
        this(keyArn, kmsClient, System::nanoTime);
    }

    AwsKmsDynamicCredentialSigner(String keyArn, KmsClient kmsClient, LongSupplier nanoTime) {
        super(Set.of(JWSAlgorithm.RS512));
        this.keyArn = keyArn;
        this.kmsClient = kmsClient;
        this.nanoTime = nanoTime;
    }

    @Override
    public JWSSigner signer() {
        return this;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void warmUp() {
        if (closed || warmUpThread != null) {
            return;
        }
        // Do not hold application readiness behind KMS, even when it is unavailable.
        warmUpThread = Thread.ofVirtual().name("dynamic-credentials-kms-warmup").start(() -> {
            try {
                publicKey();
            } catch (DynamicCredentialsException e) {
                // publicKey logs failures at their source, including lazy lookups after warm-up.
            }
        });
    }

    @Override
    public RSAPublicKey publicKey() {
        if (publicKey != null) {
            return publicKey;
        }
        throwCachedKeyFailure();
        // Signing and JWKS share a cold-start lookup, but never wait indefinitely behind KMS.
        boolean acquired;
        try {
            acquired = publicKeyLock.tryLock(KEY_LOOKUP_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DynamicCredentialsException("Interrupted while waiting for the AWS KMS public key", e, true);
        }
        if (!acquired) {
            if (publicKey != null) {
                return publicKey;
            }
            throw new DynamicCredentialsException("Timed out waiting for the AWS KMS public key lookup", null, true);
        }
        try {
            if (publicKey != null) {
                return publicKey;
            }
            throwCachedKeyFailure();
            try {
                publicKey = loadPublicKey();
                publicKeyFailure = null;
                return publicKey;
            } catch (DynamicCredentialsException e) {
                // Log the safe wrapper once per lookup, never the SDK cause or cached retries.
                if (e.isRetryable()) {
                    log.warn("AWS KMS public key lookup failed: {}", e.getMessage());
                } else {
                    log.error("AWS KMS public key lookup failed: {}", e.getMessage());
                }
                publicKeyFailure = new KeyLookupFailure(e, nanoTime.getAsLong());
                throw e;
            }
        } finally {
            publicKeyLock.unlock();
        }
    }

    private void throwCachedKeyFailure() {
        KeyLookupFailure failure = publicKeyFailure;
        if (failure != null && nanoTime.getAsLong() - failure.recordedAt() < FAILURE_CACHE_NANOS) {
            throw failure.exception();
        }
    }

    private RSAPublicKey loadPublicKey() {
        try {
            var response = kmsClient.getPublicKey(GetPublicKeyRequest.builder().keyId(keyArn).build());
            if (!response.signingAlgorithms().contains(KMS_ALGORITHM)) {
                throw new DynamicCredentialsException("The AWS KMS key does not support RS512 signing");
            }
            var keySpec = new X509EncodedKeySpec(response.publicKey().asByteArray());
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(keySpec);
        } catch (SdkException e) {
            throw kmsFailure("GetPublicKey", e);
        } catch (GeneralSecurityException e) {
            throw new DynamicCredentialsException("Could not load the AWS KMS dynamic credentials public key", e);
        }
    }

    @Override
    public Base64URL sign(JWSHeader header, byte[] signingInput) throws JOSEException {
        if (!JWSAlgorithm.RS512.equals(header.getAlgorithm())) {
            throw new JOSEException("The AWS KMS signer only supports RS512");
        }
        // Never issue credentials unless their verification key can be published.
        publicKey();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-512").digest(signingInput);
            var request = SignRequest.builder().keyId(keyArn)
                    .signingAlgorithm(KMS_ALGORITHM)
                    .messageType(MessageType.DIGEST)
                    .message(SdkBytes.fromByteArray(digest))
                    .build();
            return Base64URL.encode(kmsClient.sign(request).signature().asByteArray());
        } catch (SdkException e) {
            throw kmsFailure("Sign", e);
        } catch (GeneralSecurityException e) {
            throw new JOSEException("AWS KMS could not sign the dynamic credentials token", e);
        }
    }

    private static DynamicCredentialsException kmsFailure(String operation, SdkException exception) {
        String code = exception.getClass().getSimpleName();
        if (exception instanceof AwsServiceException aws && aws.awsErrorDetails() != null) {
            String errorCode = aws.awsErrorDetails().errorCode();
            if (errorCode != null && errorCode.matches("[A-Za-z0-9_.-]{1,128}")) {
                code = errorCode;
            }
        }
        String status = exception instanceof SdkServiceException service
                ? "; HTTP " + service.statusCode() : "";
        // Only include an error code and status, never service messages or request/response bodies.
        return new DynamicCredentialsException("AWS KMS " + operation + " failed (" + code + status + ")",
                exception, isTransient(exception));
    }

    private static boolean isTransient(SdkException exception) {
        if (exception instanceof SdkServiceException serviceException) {
            return serviceException.isThrottlingException() || serviceException.statusCode() >= 500;
        }
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiCallTimeoutException || cause instanceof ApiCallAttemptTimeoutException
                    || cause instanceof IOException) {
                return true;
            }
        }
        // For example, a missing or invalid local AWS credentials configuration is not transient.
        return false;
    }

    @PreDestroy
    synchronized void close() {
        closed = true;
        if (warmUpThread != null) {
            warmUpThread.interrupt();
        }
        kmsClient.close();
    }

    static ClientOverrideConfiguration clientOverrideConfiguration() {
        return ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofSeconds(10))
                .apiCallAttemptTimeout(Duration.ofSeconds(3))
                .build();
    }

    static KmsClient createClient(String keyArn) {
        Arn arn = Arn.tryFromString(keyArn)
                .filter(value -> "kms".equals(value.service()) && value.region().isPresent()
                        && value.accountId().isPresent() && "key".equals(value.resource().resourceType().orElse("")))
                .orElseThrow(() -> new IllegalArgumentException("DynamicCredentialKmsKeyArn must be a KMS key ARN, not an alias"));
        return KmsClient.builder().region(Region.of(arn.region().orElseThrow()))
                .overrideConfiguration(clientOverrideConfiguration()).build();
    }
}
