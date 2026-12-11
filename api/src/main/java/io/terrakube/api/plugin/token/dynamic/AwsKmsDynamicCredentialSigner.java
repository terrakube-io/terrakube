package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.impl.BaseJWSProvider;
import com.nimbusds.jose.util.Base64URL;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.arns.Arn;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GetPublicKeyRequest;
import software.amazon.awssdk.services.kms.model.MessageType;
import software.amazon.awssdk.services.kms.model.SignRequest;
import software.amazon.awssdk.services.kms.model.SigningAlgorithmSpec;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Set;

@Component
@ConditionalOnProperty(prefix = "io.terrakube.dynamic.credentials", name = "signing-provider", havingValue = "aws-kms")
public class AwsKmsDynamicCredentialSigner extends BaseJWSProvider implements DynamicCredentialSigner, JWSSigner {

    private static final SigningAlgorithmSpec KMS_ALGORITHM = SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_512;

    private final String keyArn;
    private final KmsClient kmsClient;

    @Autowired
    public AwsKmsDynamicCredentialSigner(@Value("${io.terrakube.dynamic.credentials.kms-key-arn}") String keyArn) {
        this(keyArn, createClient(keyArn));
    }

    AwsKmsDynamicCredentialSigner(String keyArn, KmsClient kmsClient) {
        super(Set.of(ALGORITHM));
        this.keyArn = keyArn;
        this.kmsClient = kmsClient;
    }

    @Override
    public JWSSigner signer() {
        return this;
    }

    @Override
    public RSAPublicKey publicKey() {
        try {
            var response = kmsClient.getPublicKey(GetPublicKeyRequest.builder().keyId(keyArn).build());
            if (!response.signingAlgorithms().contains(KMS_ALGORITHM)) {
                throw new DynamicCredentialsException("The AWS KMS key does not support RS512 signing");
            }
            var keySpec = new X509EncodedKeySpec(response.publicKey().asByteArray());
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(keySpec);
        } catch (SdkException | GeneralSecurityException e) {
            throw new DynamicCredentialsException("Could not load the AWS KMS dynamic credentials public key", e);
        }
    }

    @Override
    public Base64URL sign(JWSHeader header, byte[] signingInput) throws JOSEException {
        if (!ALGORITHM.equals(header.getAlgorithm())) {
            throw new JOSEException("The AWS KMS signer only supports RS512");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-512").digest(signingInput);
            var request = SignRequest.builder().keyId(keyArn)
                    .signingAlgorithm(KMS_ALGORITHM)
                    .messageType(MessageType.DIGEST)
                    .message(SdkBytes.fromByteArray(digest))
                    .build();
            return Base64URL.encode(kmsClient.sign(request).signature().asByteArray());
        } catch (SdkException | GeneralSecurityException e) {
            throw new JOSEException("AWS KMS could not sign the dynamic credentials token", e);
        }
    }

    @PreDestroy
    void close() {
        kmsClient.close();
    }

    private static KmsClient createClient(String keyArn) {
        Arn arn = Arn.tryFromString(keyArn)
                .filter(value -> "kms".equals(value.service()) && value.region().isPresent()
                        && value.accountId().isPresent() && "key".equals(value.resource().resourceType().orElse("")))
                .orElseThrow(() -> new IllegalArgumentException("DynamicCredentialKmsKeyArn must be a KMS key ARN, not an alias"));
        return KmsClient.builder().region(Region.of(arn.region().orElseThrow())).build();
    }
}
