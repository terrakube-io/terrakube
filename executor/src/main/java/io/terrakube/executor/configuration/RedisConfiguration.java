package io.terrakube.executor.configuration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

import io.terrakube.common.redis.RedisConfigurationSupport;

/**
 * The connection factory comes from Spring Boot's Redis auto-configuration, fed by
 * {@link RedisEnvironmentPostProcessor}. The {@code redisTemplate} (default JDK serializers) and the Jedis
 * hostname-verification customizer are inherited from {@link RedisConfigurationSupport}.
 * Disabled when {@code io.terrakube.executor.redis.enabled=false} so zero-secret executors require no Redis configuration.
 */
@Configuration
@ConditionalOnProperty(name = "io.terrakube.executor.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisConfiguration extends RedisConfigurationSupport {
}
