package io.terrakube.api.plugin.token.dynamic;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class AwsKmsDynamicCredentialWarmUpTest {
    private static KeyPair keys;

    @BeforeAll
    static void generateKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "throttled", "unsupported"})
    void readyEventWarmsKeyWithoutBlockingOrFailingApplication(String outcome, CapturedOutput output) {
        KmsClient kms = mock(KmsClient.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            if (outcome.equals("throttled")) {
                var failure = KmsException.builder();
                failure.statusCode(429);
                failure.awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException").build());
                throw failure.build();
            }
            return GetPublicKeyResponse.builder().publicKey(SdkBytes.fromByteArray(keys.getPublic().getEncoded()))
                    .signingAlgorithms(outcome.equals("unsupported") ? SigningAlgorithmSpec.ECDSA_SHA_256
                            : SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512).build();
        });
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        new ApplicationContextRunner().withUserConfiguration(DynamicCredentialSignerConfiguration.class)
                .withBean(DynamicCredentialSigner.class, () -> provider).run(context -> {
                    assertThat(context).hasNotFailed();
                    verifyNoInteractions(kms);
                    var event = new ApplicationReadyEvent(new SpringApplication(), new String[0],
                            context.getSourceApplicationContext(), Duration.ZERO);
                    try {
                        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> context.publishEvent(event));
                        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        release.countDown();
                    }
                    if (outcome.equals("success")) {
                        await().atMost(Duration.ofSeconds(2)).ignoreException(DynamicCredentialsException.class)
                                .untilAsserted(() -> assertThat(provider.publicKey()).isEqualTo(keys.getPublic()));
                    } else {
                        String error = outcome.equals("throttled") ? "ThrottlingException" : "does not support RS512";
                        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                            assertThat(output.getOut()).contains("warm-up did not complete", error);
                            assertThatThrownBy(provider::publicKey).hasMessageContaining(error);
                        });
                    }
                    context.publishEvent(event);
                    assertThat(context).hasNotFailed();
                    verify(kms, times(1)).getPublicKey(any(GetPublicKeyRequest.class));
                });
        verify(kms).close();
    }
}
