package io.terrakube.executor.configuration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class ToolsRepositoryPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void bindsTheRepository() {
        runner.withPropertyValues("io.terrakube.tools.repository=https://github.com/terrakube-io/terrakube-extensions",
                        "io.terrakube.tools.branch=main")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ToolsRepositoryProperties properties = ctx.getBean(ToolsRepositoryProperties.class);
                    assertThat(properties.getRepository()).isEqualTo("https://github.com/terrakube-io/terrakube-extensions");
                    assertThat(properties.getBranch()).isEqualTo("main");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"repository", "branch"})
    void startupFailsWhenASettingIsMissing(String key) {
        String other = "repository".equals(key) ? "branch" : "repository";
        runner.withPropertyValues("io.terrakube.tools." + other + "=value")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"repository", "branch"})
    void startupFailsWhenASettingIsAnUnresolvedPlaceholder(String key) {
        String other = "repository".equals(key) ? "branch" : "repository";
        runner.withPropertyValues("io.terrakube.tools." + other + "=value",
                        "io.terrakube.tools." + key + "=${TerrakubeToolsRepositoryThatIsNotSet}")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Configuration
    @EnableConfigurationProperties(ToolsRepositoryProperties.class)
    static class TestConfig {
    }
}
