package io.terrakube.api.plugin.token.dynamic;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AwsKmsDynamicCredentialTimeoutTest {

    @ParameterizedTest
    @ValueSource(strings = {"Sign", "GetPublicKey"})
    void aStalledKmsCallIsBoundedAndEligibleForDispatchRetry(String operation) throws Exception {
        var server = new WireMockServer(options().dynamicPort());
        server.start();
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            String publicKey = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
            server.stubFor(post(urlEqualTo("/"))
                    .withHeader("X-Amz-Target", equalTo("TrentService.GetPublicKey"))
                    .willReturn(okJson("{\"PublicKey\":\"" + publicKey
                            + "\",\"SigningAlgorithms\":[\"RSASSA_PKCS1_V1_5_SHA_512\"]}")));
            server.stubFor(post(urlEqualTo("/"))
                    .withHeader("X-Amz-Target", equalTo("TrentService." + operation))
                    .willReturn(okJson("{}").withFixedDelay(5_000)));
            var kms = KmsClient.builder().region(Region.US_EAST_1)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                    .endpointOverride(URI.create(server.baseUrl()))
                    // Production's 10s/3s values are asserted by the real-client configuration test.
                    .overrideConfiguration(ClientOverrideConfiguration.builder()
                            .apiCallTimeout(Duration.ofSeconds(1))
                            .apiCallAttemptTimeout(Duration.ofMillis(250)).build()).build();
            var signer = new AwsKmsDynamicCredentialSigner("key", kms);
            server.verify(0, postRequestedFor(urlEqualTo("/")));
            try {
                long start = System.nanoTime();
                assertThatThrownBy(() -> signer.sign(new JWSHeader(JWSAlgorithm.RS512), new byte[16]))
                        .isInstanceOf(DynamicCredentialsException.class)
                        .satisfies(error -> assertThat(((DynamicCredentialsException) error).isRetryable()).isTrue());
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
                server.verify(moreThanOrExactly(1), postRequestedFor(urlEqualTo("/"))
                        .withHeader("X-Amz-Target", equalTo("TrentService." + operation)));
            } finally {
                signer.close();
            }
        } finally {
            server.stop();
        }
    }
}
