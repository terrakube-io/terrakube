package io.terrakube.executor.configuration;

import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;

import io.terrakube.common.redis.RedisEnvironmentPostProcessorSupport;

/**
 * Maps the operator-facing {@code io.terrakube.executor.redis.*} properties (and the {@code TerrakubeRedis*}
 * environment variables behind them) onto {@code spring.data.redis.*}. The executor maps no pool settings:
 * its Jedis pool keeps the defaults it has always had. Registered in {@code META-INF/spring.factories}; the
 * mapping itself is {@link RedisEnvironmentPostProcessorSupport}.
 * <p>
 * The passwords it emits are placeholders: they resolve at bind time, after
 * {@code ExecutorSecretEnvironmentPostProcessor} has loaded any password files.
 */
public class RedisEnvironmentPostProcessor extends RedisEnvironmentPostProcessorSupport {

    /**
     * Ordered just ahead of {@code ExecutorSecretEnvironmentPostProcessor} ({@link Ordered#LOWEST_PRECEDENCE}),
     * after config data. The order does not change the result: this reads no secret, and the passwords it emits
     * are placeholders that resolve at bind time, after the secret files have been loaded.
     */
    public RedisEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        super(logFactory, "io.terrakube.executor.redis", false, Ordered.LOWEST_PRECEDENCE - 1);
    }
}
