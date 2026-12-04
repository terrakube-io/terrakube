package io.terrakube.api.plugin.streaming;

import org.springframework.context.annotation.Configuration;

import io.terrakube.common.redis.RedisConfigurationSupport;

/**
 * The connection factory comes from Spring Boot's Redis auto-configuration, fed by
 * {@link RedisEnvironmentPostProcessor}. The {@code redisTemplate} (default JDK serializers) and the Jedis
 * hostname-verification customizer are inherited from {@link RedisConfigurationSupport}.
 */
@Configuration
public class StreamingConfiguration extends RedisConfigurationSupport {
}
