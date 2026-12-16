package io.terrakube.api.plugin.streaming;

import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;

import io.terrakube.common.redis.RedisEnvironmentPostProcessorSupport;

/**
 * Maps the operator-facing {@code io.terrakube.api.redis.*} properties (and the {@code TerrakubeRedis*}
 * environment variables behind them) onto {@code spring.data.redis.*}, including the Jedis pool size and
 * wait ({@code io.terrakube.api.redis.pool.*}). Registered in {@code META-INF/spring.factories}; the mapping
 * itself is {@link RedisEnvironmentPostProcessorSupport}.
 */
public class RedisEnvironmentPostProcessor extends RedisEnvironmentPostProcessorSupport {

    /**
     * {@link Ordered#LOWEST_PRECEDENCE}, the order Spring Boot gave it when it did not implement {@link Ordered}:
     * it still runs after config data, alongside the other unordered post-processors.
     */
    public RedisEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        super(logFactory, "io.terrakube.api.redis", true, Ordered.LOWEST_PRECEDENCE);
    }
}
