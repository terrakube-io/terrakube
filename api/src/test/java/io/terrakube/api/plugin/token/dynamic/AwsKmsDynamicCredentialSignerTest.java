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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.GetPublicKeyResponse;
import software.amazon.awssdk.services.kms.model.MessageType;
import software.amazon.awssdk.services.kms.model.SignRequest;
import software.amazon.awssdk.services.kms.model.SignResponse;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

import java.security.KeyPairGenerator;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;

class AwsKmsDynamicCredentialSignerTest {

    @Test
    void workloadTokenVerifiesAgainstPublishedKmsKey() throws Exception {
        String keyArn = "arn:aws:kms:us-east-1:123456789012:key/12345678-1234-1234-1234-123456789012";
        var algorithm = SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512;
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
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
        var service = new DynamicCredentialsService();
        service.signingProvider = provider;
        service.hostname = "tf.example.com";
        service.overrideHostname = "";
        service.kid = "test-key";
        service.dynamicCredentialTtl = 30;
        var jwks = new JwksController();
        jwks.signingProvider = provider;
        jwks.kid = service.kid;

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
        KmsClient kms = mock(KmsClient.class);
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        assertThatThrownBy(() -> provider.sign(new JWSHeader(JWSAlgorithm.RS256), new byte[0]))
                .isInstanceOf(JOSEException.class).hasMessageContaining("only supports RS512");
        verifyNoInteractions(kms);
    }

    @Test
    void rejectsKeysThatDoNotSupportRs512() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenReturn(GetPublicKeyResponse.builder()
                .signingAlgorithms(SigningAlgorithmSpec.ECDSA_SHA_256).build());
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        assertThatThrownBy(provider::publicKey).isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("does not support RS512");
    }

    @Test
    void rejectsMalformedPublicKey() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class))).thenReturn(GetPublicKeyResponse.builder()
                .signingAlgorithms(SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512)
                .publicKey(SdkBytes.fromUtf8String("invalid key")).build());
        var provider = new AwsKmsDynamicCredentialSigner("key", kms);
        assertThatThrownBy(provider::publicKey).isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("Could not load");
    }

    @Test
    void kmsFailureStopsCredentialGenerationWithoutAddingAToken() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.sign(any(SignRequest.class))).thenThrow(KmsException.builder().message("denied").build());
        var service = new DynamicCredentialsService();
        service.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms);
        service.hostname = "tf.example.com";
        service.overrideHostname = "";
        service.kid = "test-key";
        service.dynamicCredentialTtl = 30;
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
                .hasMessage("Could not sign the workload identity JWT");
        assertThat(env).doesNotContainKey("TERRAKUBE_AWS_CREDENTIALS_FILE");
    }

    @Test
    void publicKeyLookupFailureCanBeRetried() {
        KmsClient kms = mock(KmsClient.class);
        when(kms.getPublicKey(any(GetPublicKeyRequest.class)))
                .thenThrow(KmsException.builder().message("unavailable").build());
        var jwks = new JwksController();
        jwks.signingProvider = new AwsKmsDynamicCredentialSigner("key", kms);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(jwks::jwksEndpoint).isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageContaining("Could not load");
        }
        verify(kms, times(2)).getPublicKey(any(GetPublicKeyRequest.class));
    }

    @Test
    void closesTheKmsClient() {
        KmsClient kms = mock(KmsClient.class);
        new AwsKmsDynamicCredentialSigner("key", kms).close();
        verify(kms).close();
    }

}
