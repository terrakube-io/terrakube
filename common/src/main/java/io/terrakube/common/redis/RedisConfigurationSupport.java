package io.terrakube.common.redis;

import javax.net.ssl.SSLParameters;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.data.redis.autoconfigure.JedisClientConfigurationBuilderCustomizer;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * The Redis beans every Terrakube application defines on top of Spring Boot's Redis auto-configuration, which
 * is fed by a {@link RedisEnvironmentPostProcessorSupport} subclass. Each application extends this class with
 * its own {@code @Configuration}; it is abstract, so it can never be registered on its own next to one, and
 * this module is never component-scanned.
 */
public abstract class RedisConfigurationSupport {

    /**
     * Keeps the default JDK serializers on purpose: keys, values and stream entries already stored in Redis
     * must stay readable by every pod.
     */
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

    /**
     * Supplies dynamic SigV4 IAM tokens for Amazon ElastiCache (via IRSA, EKS Pod Identity, or the AWS
     * default credential chain) when {@code TerrakubeRedisAwsIamAuth=true}.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = RedisEnvironmentPostProcessorSupport.AWS_IAM_AUTH_ENABLED, havingValue = "true")
    public ElastiCacheAwsIamCredentialsProvider elastiCacheAwsIamCredentialsProvider(Environment environment) {
        String username = environment.getProperty(RedisEnvironmentPostProcessorSupport.AWS_IAM_AUTH_USERNAME);
        String cacheName = environment.getProperty(RedisEnvironmentPostProcessorSupport.AWS_IAM_AUTH_CACHE_NAME);
        String region = environment.getProperty(RedisEnvironmentPostProcessorSupport.AWS_IAM_AUTH_REGION);
        boolean serverless = Boolean.TRUE.equals(environment.getProperty(
                RedisEnvironmentPostProcessorSupport.AWS_IAM_AUTH_SERVERLESS, Boolean.class, false));
        return ElastiCacheAwsIamCredentialsProvider.create(username, cacheName, region, serverless);
    }

    /**
     * Wires the dynamic ElastiCache IAM {@code RedisCredentialsProvider} into Jedis when IAM authentication is
     * active. No-op when IAM authentication is disabled.
     */
    @Bean
    public JedisClientConfigurationBuilderCustomizer redisAwsIamAuth(
            ObjectProvider<ElastiCacheAwsIamCredentialsProvider> credentialsProvider) {
        ElastiCacheAwsIamCredentialsProvider provider = credentialsProvider.getIfAvailable();
        if (provider == null) {
            return builder -> {
            };
        }
        return builder -> builder.customizeClientConfig(config -> config.credentialsProvider(provider));
    }
}
