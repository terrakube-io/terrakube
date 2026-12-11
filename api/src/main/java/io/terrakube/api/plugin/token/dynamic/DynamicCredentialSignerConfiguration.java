package io.terrakube.api.plugin.token.dynamic;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;

@Configuration(proxyBeanMethods = false)
public class DynamicCredentialSignerConfiguration {

    @Bean
    @ConditionalOnMissingBean(DynamicCredentialSigner.class)
    DynamicCredentialSigner dynamicCredentialSigner(
            @Value("${io.terrakube.dynamic.credentials.signing-provider:pem}") String provider,
            @Value("${io.terrakube.dynamic.credentials.public-key-path:}") String publicKeyPath,
            @Value("${io.terrakube.dynamic.credentials.private-key-path:}") String privateKeyPath,
            @Value("${io.terrakube.dynamic.credentials.kms-key-arn:}") String keyArn) {
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "", "pem" -> new PemDynamicCredentialSigner(publicKeyPath, privateKeyPath);
            case "aws-kms" -> new AwsKmsDynamicCredentialSigner(keyArn);
            default -> throw new IllegalArgumentException(
                    "DynamicCredentialSigningProvider must be 'pem' or 'aws-kms'; received '" + provider + "'");
        };
    }
}
