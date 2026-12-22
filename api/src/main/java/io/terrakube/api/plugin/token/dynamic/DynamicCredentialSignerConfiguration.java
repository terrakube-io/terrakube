package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JWSAlgorithm;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DynamicCredentialsProperties.class)
public class DynamicCredentialSignerConfiguration {

    private static final Set<JWSAlgorithm> SUPPORTED_ALGORITHMS = Set.of(JWSAlgorithm.RS256, JWSAlgorithm.RS512);

    @Bean
    @ConditionalOnMissingBean(DynamicCredentialSigner.class)
    DynamicCredentialSigner dynamicCredentialSigner(DynamicCredentialsProperties properties) {
        JWSAlgorithm algorithm = algorithm(properties.getAlgorithm());
        String provider = properties.getSigningProvider() != null ? properties.getSigningProvider() : "";
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "", "pem" -> new PemDynamicCredentialSigner(
                    properties.getPublicKeyPath(), properties.getPrivateKeyPath(), algorithm);
            case "aws-kms" -> {
                // KMS only signs with RS512
                if (!JWSAlgorithm.RS512.equals(algorithm)) {
                    throw new IllegalArgumentException(
                            "DynamicCredentialAlgorithm must be 'RS512' with 'aws-kms'; received '" + properties.getAlgorithm() + "'");
                }
                yield new AwsKmsDynamicCredentialSigner(properties.getKmsKeyArn());
            }
            default -> throw new IllegalArgumentException(
                    "DynamicCredentialSigningProvider must be 'pem' or 'aws-kms'; received '" + provider + "'");
        };
    }

    static JWSAlgorithm algorithm(String configured) {
        String name = configured != null ? configured.trim().toUpperCase(Locale.ROOT) : "";
        JWSAlgorithm algorithm = name.isEmpty() ? JWSAlgorithm.RS512 : JWSAlgorithm.parse(name);
        if (!SUPPORTED_ALGORITHMS.contains(algorithm)) {
            throw new IllegalArgumentException(
                    "DynamicCredentialAlgorithm must be 'RS256' or 'RS512'; received '" + configured + "'");
        }
        return algorithm;
    }
}
