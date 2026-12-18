package io.terrakube.api.plugin.token.dynamic;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DynamicCredentialsProperties.class)
public class DynamicCredentialSignerConfiguration {

    @Bean
    @ConditionalOnMissingBean(DynamicCredentialSigner.class)
    DynamicCredentialSigner dynamicCredentialSigner(DynamicCredentialsProperties properties) {
        String provider = properties.getSigningProvider() != null ? properties.getSigningProvider() : "";
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "", "pem" -> new PemDynamicCredentialSigner(
                    properties.getPublicKeyPath(), properties.getPrivateKeyPath());
            case "aws-kms" -> new AwsKmsDynamicCredentialSigner(properties.getKmsKeyArn());
            default -> throw new IllegalArgumentException(
                    "DynamicCredentialSigningProvider must be 'pem' or 'aws-kms'; received '" + provider + "'");
        };
    }
}
