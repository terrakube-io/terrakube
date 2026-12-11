package io.terrakube.api.plugin.token.dynamic;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class DynamicCredentialSignerConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PemDynamicCredentialSigner.class, AwsKmsDynamicCredentialSigner.class)
            .withPropertyValues(
                    "io.terrakube.dynamic.credentials.public-key-path=",
                    "io.terrakube.dynamic.credentials.private-key-path=");

    @Test
    void defaultsToPemWithoutRequiringAwsConfiguration() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(DynamicCredentialSigner.class);
            assertThat(context.getBean(DynamicCredentialSigner.class)).isInstanceOf(PemDynamicCredentialSigner.class);
        });
    }

    @Test
    void selectsKmsWithoutPemFilesOrAConfiguredDefaultAwsRegion() {
        contextRunner.withPropertyValues(
                "io.terrakube.dynamic.credentials.signing-provider=aws-kms",
                "io.terrakube.dynamic.credentials.kms-key-arn=arn:aws:kms:us-east-1:123456789012:key/12345678-1234-1234-1234-123456789012")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(DynamicCredentialSigner.class);
                    assertThat(context.getBean(DynamicCredentialSigner.class)).isInstanceOf(AwsKmsDynamicCredentialSigner.class);
                });
    }

    @Test
    void kmsConfigurationFailsAtStartupForAnAlias() {
        contextRunner.withPropertyValues(
                "io.terrakube.dynamic.credentials.signing-provider=aws-kms",
                "io.terrakube.dynamic.credentials.kms-key-arn=alias/workload")
                .run(context -> assertThat(context).hasFailed());
    }
}
