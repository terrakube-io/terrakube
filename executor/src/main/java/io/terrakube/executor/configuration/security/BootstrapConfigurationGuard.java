package io.terrakube.executor.configuration.security;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.util.StringUtils;

public final class BootstrapConfigurationGuard implements EnvironmentPostProcessor, Ordered {
    static boolean enabled(ConfigurableEnvironment env) {
        return env.getProperty("io.terrakube.executor.bootstrap-auth.enabled", Boolean.class,
                env.getProperty("ExecutorBootstrapAuthEnabled", Boolean.class, false));
    }

    @Override
    public int getOrder() { return LOWEST_PRECEDENCE - 2; }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        boolean bootstrap = enabled(env);
        String state = env.getProperty("io.terrakube.executor.plugin.tfstate.type", env.getProperty("TerraformStateType", ""));
        if (bootstrap != "ApiTerraformStateImpl".equals(state)
                || bootstrap != env.getProperty("ExecutorBootstrapAuthEnabled", Boolean.class, bootstrap)
                || !state.equals(env.getProperty("TerraformStateType", state))) fail();
        if (!bootstrap) return;
        require(env, "io.terrakube.executor.plugin.tfstate.http-backend", "TerraformStateHttpBackend", true);
        require(env, "io.executor.log-via-api", "LogViaApi", true);
        require(env, "io.terrakube.executor.redis.enabled", "ExecutorRedisEnabled", false);

        var keys = new HashSet<>(InternalSecretLoader.FILE_PROPERTY_TO_CANONICAL_PROPERTY.keySet());
        keys.addAll(InternalSecretLoader.SECRET_KEY_TO_CANONICAL_PROPERTY.keySet());
        keys.addAll(InternalSecretLoader.SECRET_KEY_TO_CANONICAL_PROPERTY.values());
        for (String key : InternalSecretLoader.KNOWN_OUTPUT_SECRET_KEYS) {
            keys.add(key);
            keys.add(key + "File");
        }
        keys.addAll(List.of("AzureAccountKey", "AzureConnectionString", "spring.data.redis.password",
                "spring.data.redis.sentinel.password", "ExecutorSecretsDirectory", "ExecutorSecretsFile",
                "io.terrakube.executor.secrets.directory", "io.terrakube.executor.secrets.file"));
        for (String key : keys) {
            if (StringUtils.hasText(env.getProperty(key))) fail();
        }
        for (String path : List.of(InternalSecretLoader.DEFAULT_SECRETS_DIRECTORY,
                InternalSecretLoader.LEGACY_INTERNAL_SECRET_DIRECTORY)) {
            File directory = new File(path);
            if (directory.exists()) {
                String[] files = directory.list();
                if (files == null || files.length > 0) fail();
            }
        }
    }

    private static void require(ConfigurableEnvironment env, String property, String alias, boolean expected) {
        if (env.getProperty(property, Boolean.class, env.getProperty(alias, Boolean.class, !expected)) != expected
                || env.getProperty(alias, Boolean.class, expected) != expected) fail();
    }

    private static void fail() {
        throw new IllegalStateException("Incompatible executor authentication, storage, logging or credential configuration");
    }
}
