package io.terrakube.api.plugin.streaming;

import javax.net.ssl.SSLParameters;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.data.redis.autoconfigure.JedisClientConfigurationBuilderCustomizer;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * The connection factory comes from Spring Boot's Redis auto-configuration, fed by
 * {@link RedisEnvironmentPostProcessor}. This template keeps the default JDK serializers on purpose:
 * keys, values and stream entries already stored in Redis must stay readable by every pod.
 */
@Configuration
public class StreamingConfiguration {

    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory redisConnectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(redisConnectionFactory);
        return template;
    }

    /**
     * Boot always hands Jedis a non-null {@link SSLParameters} without endpoint identification, which turns
     * off the hostname check Jedis does by default (and the hand-written factory relied on). Put it back,
     * keeping the bundle's protocols and ciphers exactly as Boot applied them. No-op when Redis SSL is off.
     */
    @Bean
    public JedisClientConfigurationBuilderCustomizer redisHostnameVerification(
            ObjectProvider<DataRedisConnectionDetails> connectionDetails) {
        return builder -> {
            DataRedisConnectionDetails details = connectionDetails.getIfAvailable();
            SslBundle bundle = (details != null) ? details.getSslBundle() : null;
            if (bundle == null) {
                return;
            }
            SslOptions options = bundle.getOptions();
            SSLParameters parameters = new SSLParameters();
            if (options.getCiphers() != null) {
                parameters.setCipherSuites(options.getCiphers());
            }
            if (options.getEnabledProtocols() != null) {
                parameters.setProtocols(options.getEnabledProtocols());
            }
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            builder.useSsl().sslParameters(parameters);
        };
    }
}
