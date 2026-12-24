package io.terrakube.executor.configuration;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

import io.terrakube.common.redis.RedisEnvironmentPostProcessorSupport;

/**
 * Maps the operator-facing {@code io.terrakube.executor.redis.*} properties (and the {@code TerrakubeRedis*}
 * environment variables behind them) onto {@code spring.data.redis.*}. The executor maps no pool settings:
 * its Jedis pool keeps the defaults it has always had. Registered in {@code META-INF/spring.factories}; the
 * mapping itself is {@link RedisEnvironmentPostProcessorSupport}.
 * <p>
 * When {@code io.terrakube.executor.redis.enabled=false}, skips Redis property mapping and excludes
 * Spring Boot's Redis auto-configuration classes so zero-secret executors require no Redis host or credentials
 * (requires {@code io.executor.log-via-api=true}).
 * <p>
 * The passwords it emits are placeholders: they resolve at bind time, after
 * {@code ExecutorSecretEnvironmentPostProcessor} has loaded any password files.
 */
public class RedisEnvironmentPostProcessor extends RedisEnvironmentPostProcessorSupport {

    static final String DISABLED_PROPERTY_SOURCE_NAME = "terrakubeRedisDisabled";
    private static final List<String> REDIS_AUTO_CONFIGURATIONS = List.of(
            "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration"
    );

    /**
     * Ordered just ahead of {@code ExecutorSecretEnvironmentPostProcessor} ({@link Ordered#LOWEST_PRECEDENCE}),
     * after config data. The order does not change the result: this reads no secret, and the passwords it emits
     * are placeholders that resolve at bind time, after the secret files have been loaded.
     */
    public RedisEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        super(logFactory, "io.terrakube.executor.redis", false, Ordered.LOWEST_PRECEDENCE - 1);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Binder binder = Binder.get(environment);
        boolean redisEnabled = binder.bind("io.terrakube.executor.redis.enabled", Boolean.class).orElse(true);
        if (redisEnabled) {
            super.postProcessEnvironment(environment, application);
            if (!environment.containsProperty("spring.data.redis.cluster.nodes")
                    && !environment.containsProperty("spring.data.redis.sentinel.nodes")
                    && !StringUtils.hasText(binder.bind("io.terrakube.executor.redis.hostname", String.class).orElse(null))) {
                throw new IllegalStateException(
                        "Redis hostname (io.terrakube.executor.redis.hostname / TerrakubeRedisHostname) must be set when io.terrakube.executor.redis.enabled=true");
            }
            return;
        }
        boolean logViaApi = binder.bind("io.executor.log-via-api", Boolean.class).orElse(false);
        if (!logViaApi) {
            throw new IllegalStateException(
                    "io.executor.log-via-api (LogViaApi) must be true when io.terrakube.executor.redis.enabled (ExecutorRedisEnabled) is false");
        }
        if (environment.getPropertySources().contains(DISABLED_PROPERTY_SOURCE_NAME)) {
            return;
        }
        ClassLoader classLoader = application != null ? application.getClassLoader() : getClass().getClassLoader();
        Set<String> excludes = new LinkedHashSet<>(
                binder.bind("spring.autoconfigure.exclude", Bindable.listOf(String.class)).orElse(List.of()));
        for (String candidate : REDIS_AUTO_CONFIGURATIONS) {
            if (ClassUtils.isPresent(candidate, classLoader)) {
                excludes.add(candidate);
            }
        }
        if (!excludes.isEmpty()) {
            environment.getPropertySources().addFirst(
                    new MapPropertySource(DISABLED_PROPERTY_SOURCE_NAME,
                            Map.of("spring.autoconfigure.exclude", String.join(",", excludes))));
        }
    }
}
