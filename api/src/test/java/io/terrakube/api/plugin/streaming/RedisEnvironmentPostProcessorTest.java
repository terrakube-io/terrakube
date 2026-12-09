package io.terrakube.api.plugin.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.function.Supplier;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

import io.terrakube.common.redis.ElastiCacheAwsIamCredentialsProvider;
import software.amazon.awssdk.regions.Region;


/**
 * Proves the API's wiring of the shared Redis mapping: the {@code io.terrakube.api.redis.*} prefix, the pool
 * settings only the API maps, the {@code spring.factories} registration and the {@code TerrakubeRedis*}
 * variables in the real {@code application.properties}. The mapping itself is tested in the common module.
 */
class RedisEnvironmentPostProcessorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
            .withUserConfiguration(StreamingConfiguration.class, NoStartup.class)
            .withPropertyValues(
                    "io.terrakube.api.redis.hostname=redis.example",
                    "io.terrakube.api.redis.port=6380",
                    "io.terrakube.api.redis.username=",
                    "io.terrakube.api.redis.password=",
                    "io.terrakube.api.redis.ssl=false",
                    "io.terrakube.api.redis.truststorePath=",
                    "io.terrakube.api.redis.truststorePassword=",
                    "io.terrakube.api.redis.cluster.nodes=",
                    "io.terrakube.api.redis.cluster.max-redirects=0",
                    "io.terrakube.api.redis.sentinel.master=",
                    "io.terrakube.api.redis.sentinel.nodes=",
                    "io.terrakube.api.redis.sentinel.username=",
                    "io.terrakube.api.redis.sentinel.password=")
            .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                    .postProcessEnvironment(context.getEnvironment(), new SpringApplication()));

    @Test
    void standaloneCredentialsPoolAndTimeoutsMatchPreviousFactory() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.username=redisUser",
                        "io.terrakube.api.redis.password=redisPass",
                        "io.terrakube.api.redis.pool.max-total=32",
                        "io.terrakube.api.redis.pool.max-wait=7s")
                .run(context -> {
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
                    assertThat(standalone.getHostName()).isEqualTo("redis.example");
                    assertThat(standalone.getPort()).isEqualTo(6380);
                    assertThat(standalone.getUsername()).isEqualTo("redisUser");
                    assertThat(standalone.getPassword()).isEqualTo(RedisPassword.of("redisPass"));

                    GenericObjectPoolConfig<?> pool = factory.getClientConfiguration().getPoolConfig().orElseThrow();
                    assertThat(factory.getClientConfiguration().isUsePooling()).isTrue();
                    assertThat(pool.getMaxTotal()).isEqualTo(32);
                    assertThat(pool.getMaxIdle()).isEqualTo(32);
                    assertThat(pool.getMaxWaitDuration()).isEqualTo(Duration.ofSeconds(7));
                    assertThat(factory.getClientConfiguration().getReadTimeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(factory.getClientConfiguration().getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Test
    void malformedSentinelNodeFailsWithItsPosition() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.sentinel.master=mymaster",
                        "io.terrakube.api.redis.sentinel.nodes=10.0.0.1:26379,sentinel-without-port")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessage("Invalid Redis node at position 2 of io.terrakube.api.redis.sentinel.nodes"
                                + " (TerrakubeRedisSentinelNodes): expected host:port"));
    }

    @Test
    void environmentVariablesFromApplicationPropertiesKeepWorking() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(StreamingConfiguration.class, NoStartup.class)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
                .withPropertyValues(
                        "TerrakubeRedisHostname=env-redis",
                        "TerrakubeRedisPort=6390",
                        "TerrakubeRedisPassword=envPass",
                        "TerrakubeRedisPoolMaxTotal=16",
                        "TerrakubeRedisPoolMaxWait=3s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
                    assertThat(standalone.getHostName()).isEqualTo("env-redis");
                    assertThat(standalone.getPort()).isEqualTo(6390);
                    assertThat(standalone.getUsername()).isNullOrEmpty();
                    assertThat(standalone.getPassword()).isEqualTo(RedisPassword.of("envPass"));
                    assertThat(factory.isUseSsl()).isFalse();
                    assertThat(factory.getSentinelConfiguration()).isNull();
                    assertThat(factory.getClusterConfiguration()).isNull();
                    GenericObjectPoolConfig<?> pool = factory.getClientConfiguration().getPoolConfig().orElseThrow();
                    assertThat(pool.getMaxTotal()).isEqualTo(16);
                    assertThat(pool.getMaxIdle()).isEqualTo(16);
                    assertThat(pool.getMaxWaitDuration()).isEqualTo(Duration.ofSeconds(3));
                });
    }

    @Test
    void springApplicationRegistersThePostProcessorAndUsesVirtualThreads() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("TerrakubeRedisHostname=wired-redis", "TerrakubeRedisPort=6391",
                        "TerrakubeRedisPassword=wiredPass")
                .run()) {
            assertThat(context.getEnvironment().getPropertySources()
                    .contains("terrakubeRedis")).isTrue();
            assertThat(context.getEnvironment().getProperty("spring.threads.virtual.enabled")).isEqualTo("true");
            assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(JedisConnectionFactory.class);
            assertThat(context.containsBean("redisConnectionFactoryVirtualThreads")).isTrue();
            assertThat(context.containsBean("redisConnectionFactory")).isFalse();
            assertThat(context.getBean("redisTemplate", RedisTemplate.class).getConnectionFactory())
                    .isSameAs(context.getBean(RedisConnectionFactory.class));
            assertThat(context.containsBean("redisHostnameVerification")).isTrue();
            RedisStandaloneConfiguration standalone = context.getBean(JedisConnectionFactory.class)
                    .getStandaloneConfiguration();
            assertThat(standalone.getHostName()).isEqualTo("wired-redis");
            assertThat(standalone.getPort()).isEqualTo(6391);
            assertThat(standalone.getPassword()).isEqualTo(RedisPassword.of("wiredPass"));
        }
    }

    @Test
    void staysUnorderedLikeTheOtherApiPostProcessors() {
        assertThat(new RedisEnvironmentPostProcessor(Supplier::get).getOrder()).isEqualTo(Ordered.LOWEST_PRECEDENCE);
    }

    @Test
    void awsIamAuthEnvironmentVariablesWireElastiCacheCredentialsProvider() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(StreamingConfiguration.class, NoStartup.class)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
                .withPropertyValues(
                        "TerrakubeRedisHostname=my-cache.abc123.serverless.use1.cache.amazonaws.com",
                        "TerrakubeRedisPort=6379",
                        "TerrakubeRedisUsername=terrakube-api-user",
                        "TerrakubeRedisAwsIamAuth=true",
                        "TerrakubeRedisAwsCacheName=my-cache",
                        "TerrakubeRedisAwsRegion=us-east-1",
                        "TerrakubeRedisAwsServerless=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    ElastiCacheAwsIamCredentialsProvider provider =
                            context.getBean(ElastiCacheAwsIamCredentialsProvider.class);
                    assertThat(provider.getUsername()).isEqualTo("terrakube-api-user");
                    assertThat(provider.getCacheName()).isEqualTo("my-cache");
                    assertThat(provider.getRegion()).isEqualTo(Region.US_EAST_1);
                    assertThat(provider.isServerless()).isTrue();
                });
    }

    /** Only the Redis slice, so the run goes through spring.factories and application.properties. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ SslAutoConfiguration.class, DataRedisAutoConfiguration.class })
    @Import({ StreamingConfiguration.class, NoStartup.class })
    static class BootWiring {
    }

    /** Sentinel and cluster factories connect on start; these tests only inspect the configuration. */
    @Configuration(proxyBeanMethods = false)
    static class NoStartup {

        @Bean
        static BeanPostProcessor noJedisStartup() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof JedisConnectionFactory factory) {
                        factory.setEarlyStartup(false);
                        factory.setAutoStartup(false);
                    }
                    return bean;
                }
            };
        }
    }
}
