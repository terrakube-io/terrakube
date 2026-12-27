package io.terrakube.executor.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

import io.terrakube.common.redis.ElastiCacheAwsIamCredentialsProvider;
import io.terrakube.executor.configuration.security.ExecutorSecretEnvironmentPostProcessor;
import software.amazon.awssdk.regions.Region;

/**
 * Proves the executor's wiring of the shared Redis mapping: the {@code io.terrakube.executor.redis.*} prefix,
 * no pool settings, the {@code spring.factories} registration, the order relative to
 * {@link ExecutorSecretEnvironmentPostProcessor} and the {@code TerrakubeRedis*} variables in the real
 * {@code application.properties}. The mapping itself is tested in the common module.
 */
class RedisEnvironmentPostProcessorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
            .withUserConfiguration(RedisConfiguration.class, NoStartup.class)
            .withPropertyValues(
                    "io.terrakube.executor.redis.hostname=redis.example",
                    "io.terrakube.executor.redis.port=6380",
                    "io.terrakube.executor.redis.timeout=10000",
                    "io.terrakube.executor.redis.username=",
                    "io.terrakube.executor.redis.password=",
                    "io.terrakube.executor.redis.ssl=false",
                    "io.terrakube.executor.redis.truststorePath=",
                    "io.terrakube.executor.redis.truststorePassword=",
                    "io.terrakube.executor.redis.cluster.nodes=",
                    "io.terrakube.executor.redis.cluster.max-redirects=0",
                    "io.terrakube.executor.redis.sentinel.master=",
                    "io.terrakube.executor.redis.sentinel.nodes=",
                    "io.terrakube.executor.redis.sentinel.username=",
                    "io.terrakube.executor.redis.sentinel.password=")
            .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                    .postProcessEnvironment(context.getEnvironment(), new SpringApplication()));

    @Test
    void standaloneWithoutCredentialsSendsNoAuthAndKeepsJedisDefaults() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);

            RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
            assertThat(standalone.getHostName()).isEqualTo("redis.example");
            assertThat(standalone.getPort()).isEqualTo(6380);
            assertThat(standalone.getUsername()).isNullOrEmpty();
            assertThat(standalone.getPassword()).isEqualTo(RedisPassword.none());

            // The hand-written factory used JedisClientConfiguration's defaults: pooled, 8 connections, no
            // wait limit, 2s timeouts. io.terrakube.executor.redis.timeout was never a client setting.
            GenericObjectPoolConfig<?> pool = factory.getClientConfiguration().getPoolConfig().orElseThrow();
            assertThat(factory.getClientConfiguration().isUsePooling()).isTrue();
            assertThat(pool.getMaxTotal()).isEqualTo(8);
            assertThat(pool.getMaxIdle()).isEqualTo(8);
            assertThat(pool.getMinIdle()).isZero();
            assertThat(pool.getMaxWaitDuration().isNegative()).isTrue();
            assertThat(pool.getTestWhileIdle()).isTrue();
            assertThat(factory.getClientConfiguration().getReadTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(factory.getClientConfiguration().getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
        });
    }

    @Test
    void malformedSentinelNodeFailsWithItsPosition() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.sentinel.master=mymaster",
                        "io.terrakube.executor.redis.sentinel.nodes=10.0.0.1:26379,sentinel-without-port")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessage("Invalid Redis node at position 2 of io.terrakube.executor.redis.sentinel.nodes"
                                + " (TerrakubeRedisSentinelNodes): expected host:port"));
    }

    @Test
    void environmentVariablesFromApplicationPropertiesKeepWorking() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(RedisConfiguration.class, NoStartup.class)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
                .withPropertyValues(
                        "TerrakubeRedisHostname=env-redis",
                        "TerrakubeRedisPort=6390",
                        "TerrakubeRedisUsername=envUser",
                        "TerrakubeRedisPassword=envPass",
                        "TerrakubeRedisSentinelMaster=envMaster",
                        "TerrakubeRedisSentinelNodes=10.0.0.9:26379",
                        "TerrakubeRedisSentinelUsername=envSentinelUser",
                        "TerrakubeRedisSentinelPassword=envSentinelPass")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RedisSentinelConfiguration sentinel = context.getBean(JedisConnectionFactory.class)
                            .getSentinelConfiguration();
                    assertThat(sentinel).isNotNull();
                    assertThat(sentinel.getMaster().getName()).isEqualTo("envMaster");
                    assertThat(sentinel.getSentinels()).containsExactly(new RedisNode("10.0.0.9", 26379));
                    assertThat(sentinel.getUsername()).isEqualTo("envSentinelUser");
                    assertThat(sentinel.getPassword()).isEqualTo(RedisPassword.of("envSentinelPass"));
                    // Only standalone mode maps the host and port.
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.host")).isNull();
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.port")).isNull();
                });
    }

    @Test
    void springApplicationRegistersThePostProcessorAndBuildsAJedisFactory() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("TerrakubeRedisHostname=wired-redis", "TerrakubeRedisPort=6391",
                        "TerrakubeRedisPassword=wiredPass")
                .properties("TerraformStateType=HttpTerraformStateImpl")
                .run()) {
            assertThat(context.getEnvironment().getPropertySources()
                    .contains("terrakubeRedis")).isTrue();
            assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(JedisConnectionFactory.class);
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
    void passwordFromSecretFileResolvesWhicheverPostProcessorRunsFirst(@TempDir File dir) throws Exception {
        File secrets = new File(dir, "secrets");
        assertThat(secrets.mkdirs()).isTrue();
        Files.writeString(new File(secrets, "TerrakubeRedisPassword").toPath(), "file-secret", StandardCharsets.UTF_8);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "io.terrakube.executor.secrets.directory", secrets.getAbsolutePath(),
                "io.terrakube.executor.redis.hostname", "redis.example",
                "io.terrakube.executor.redis.port", "6379")));

        new RedisEnvironmentPostProcessor(Supplier::get).postProcessEnvironment(environment, new SpringApplication());
        new ExecutorSecretEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        DataRedisProperties properties = Binder.get(environment)
                .bind("spring.data.redis", DataRedisProperties.class).get();
        assertThat(properties.getPassword()).isEqualTo("file-secret");
        assertThat(environment.getPropertySources().get("terrakubeRedis")
                .getProperty("spring.data.redis.password")).isEqualTo("${io.terrakube.executor.redis.password:}");
    }

    @Test
    void trustStorePasswordFromSecretFileResolves(@TempDir File dir) throws Exception {
        File secrets = new File(dir, "secrets");
        assertThat(secrets.mkdirs()).isTrue();
        Files.writeString(new File(secrets, "TerrakubeRedisTruststorePassword").toPath(), "trust-secret",
                StandardCharsets.UTF_8);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "io.terrakube.executor.secrets.directory", secrets.getAbsolutePath(),
                "io.terrakube.executor.redis.hostname", "redis.local",
                "io.terrakube.executor.redis.ssl", "true",
                "io.terrakube.executor.redis.truststorePath", "/certs/redis.jks",
                "io.terrakube.executor.redis.truststorePassword", "")));

        new RedisEnvironmentPostProcessor(Supplier::get).postProcessEnvironment(environment, new SpringApplication());
        new ExecutorSecretEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(Binder.get(environment).bind("spring.ssl.bundle.jks.terrakube-redis.truststore.password",
                String.class).get()).isEqualTo("trust-secret");
    }

    @Test
    void sentinelPasswordFromSecretFileResolves(@TempDir File dir) throws Exception {
        File secrets = new File(dir, "secrets");
        assertThat(secrets.mkdirs()).isTrue();
        Files.writeString(new File(secrets, "TerrakubeRedisSentinelPassword").toPath(), "sentinel-secret",
                StandardCharsets.UTF_8);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "io.terrakube.executor.secrets.directory", secrets.getAbsolutePath(),
                "io.terrakube.executor.redis.password", "top-level-password",
                "io.terrakube.executor.redis.sentinel.master", "mymaster",
                "io.terrakube.executor.redis.sentinel.nodes", "10.0.0.1:26379")));

        new RedisEnvironmentPostProcessor(Supplier::get).postProcessEnvironment(environment, new SpringApplication());
        new ExecutorSecretEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        // Sentinel mode authenticates the master with the sentinel password; no port is needed in this mode.
        DataRedisProperties properties = Binder.get(environment)
                .bind("spring.data.redis", DataRedisProperties.class).get();
        assertThat(properties.getPassword()).isEqualTo("sentinel-secret");
        assertThat(properties.getSentinel().getMaster()).isEqualTo("mymaster");
    }

    @Test
    void runsJustBeforeTheSecretPostProcessor() {
        assertThat(new RedisEnvironmentPostProcessor(Supplier::get).getOrder())
                .isLessThan(new ExecutorSecretEnvironmentPostProcessor().getOrder());
    }

    @Test
    void awsIamAuthEnvironmentVariablesWireElastiCacheCredentialsProvider() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(RedisConfiguration.class, NoStartup.class)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
                .withPropertyValues(
                        "TerrakubeRedisHostname=my-rg.abc123.ng.0001.use1.cache.amazonaws.com",
                        "TerrakubeRedisPort=6379",
                        "TerrakubeRedisUsername=terrakube-executor-user",
                        "TerrakubeRedisAwsIamAuth=true",
                        "TerrakubeRedisAwsCacheName=my-rg",
                        "TerrakubeRedisAwsRegion=us-east-1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    ElastiCacheAwsIamCredentialsProvider provider =
                            context.getBean(ElastiCacheAwsIamCredentialsProvider.class);
                    assertThat(provider.getUsername()).isEqualTo("terrakube-executor-user");
                    assertThat(provider.getCacheName()).isEqualTo("my-rg");
                    assertThat(provider.getRegion()).isEqualTo(Region.US_EAST_1);
                    assertThat(provider.isServerless()).isFalse();
                });
    }

    @Test
    void redisDisabledWithLogViaApiSkipsRedisMappingAndExcludesRedisAutoConfiguration() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("ExecutorRedisEnabled=false", "LogViaApi=true")
                .properties("TerraformStateType=HttpTerraformStateImpl")
                .run()) {
            assertThat(context.getEnvironment().getPropertySources().contains("terrakubeRedis")).isFalse();
            assertThat(context.getEnvironment().getPropertySources()
                    .contains(RedisEnvironmentPostProcessor.DISABLED_PROPERTY_SOURCE_NAME)).isTrue();
            assertThat(context.getEnvironment().getProperty("spring.autoconfigure.exclude"))
                    .contains(DataRedisAutoConfiguration.class.getName());
            assertThat(context.getBeansOfType(RedisConnectionFactory.class)).isEmpty();
            assertThat(context.getBeansOfType(RedisTemplate.class)).isEmpty();
        }
    }

    @Test
    void logViaApiAloneKeepsRedisEnabledByDefault() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("LogViaApi=true", "TerrakubeRedisHostname=redis.example")
                .properties("TerraformStateType=HttpTerraformStateImpl")
                .run()) {
            assertThat(context.getEnvironment().getPropertySources().contains("terrakubeRedis")).isTrue();
            assertThat(context.getEnvironment().getPropertySources()
                    .contains(RedisEnvironmentPostProcessor.DISABLED_PROPERTY_SOURCE_NAME)).isFalse();
            assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(JedisConnectionFactory.class);
            assertThat(context.getBean("redisTemplate", RedisTemplate.class)).isNotNull();
        }
    }

    @Test
    void redisDisabledWithoutLogViaApiFailsFast() {
        runner.withPropertyValues("io.terrakube.executor.redis.enabled=false", "io.executor.log-via-api=false")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("LogViaApi");
                });
    }

    @Test
    void standaloneWithoutHostnameFailsFastWhenRedisIsEnabledEvenWithLogViaApiTrue() {
        runner.withPropertyValues("io.terrakube.executor.redis.hostname=", "io.executor.log-via-api=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Redis hostname");
                });
    }

    /** Only the Redis slice, so the run goes through spring.factories and application.properties. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ SslAutoConfiguration.class, DataRedisAutoConfiguration.class })
    @Import({ RedisConfiguration.class, NoStartup.class })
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
