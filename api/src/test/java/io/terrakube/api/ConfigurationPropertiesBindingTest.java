package io.terrakube.api;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigurationPropertiesBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WebhookProperties.class)
    static class TestConfig {
    }

    @Test
    void webhookInsecureSslDefaultsToVerifiedTls() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(WebhookProperties.class).getInsecureSsl()).isEqualTo("0");
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void webhookInsecureSslOneWarnsAtStartup(CapturedOutput output) {
        runner.withPropertyValues("io.terrakube.webhook.insecure-ssl=1")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(WebhookProperties.class).getInsecureSsl()).isEqualTo("1");
                });
        assertThat(output).contains("io.terrakube.webhook.insecure-ssl=1");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void webhookInsecureSslZeroDoesNotWarnAtStartup(CapturedOutput output) {
        runner.run(ctx -> assertThat(ctx).hasNotFailed());
        assertThat(output).doesNotContain("io.terrakube.webhook.insecure-ssl=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "true", ""})
    void startupFailsWhenWebhookInsecureSslIsNotZeroOrOne(String value) {
        runner.withPropertyValues("io.terrakube.webhook.insecure-ssl=" + value)
                .run(ctx -> assertThat(ctx).hasFailed());
    }
}
