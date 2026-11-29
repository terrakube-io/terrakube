package io.terrakube.executor.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.time.Duration;
import java.util.List;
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
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;

import io.terrakube.executor.configuration.security.ExecutorSecretEnvironmentPostProcessor;

/**
 * Proves that the operator-facing {@code io.terrakube.executor.redis.*} properties produce the same Jedis
 * connection factory through Spring Boot's auto-configuration as the hand-written factory did.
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
            assertThat(factory.getSentinelConfiguration()).isNull();
            assertThat(factory.getClusterConfiguration()).isNull();
            assertThat(factory.isUseSsl()).isFalse();
            assertThat(factory.getClientConfiguration().getSslParameters()).isEmpty();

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
    void standaloneCredentialsAreSent() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.username=redisUser",
                        "io.terrakube.executor.redis.password=redisPass")
                .run(context -> {
                    RedisStandaloneConfiguration standalone = context.getBean(JedisConnectionFactory.class)
                            .getStandaloneConfiguration();
                    assertThat(standalone.getUsername()).isEqualTo("redisUser");
                    assertThat(standalone.getPassword()).isEqualTo(RedisPassword.of("redisPass"));
                });
    }

    @Test
    void sentinelAuthenticatesTheMasterWithSentinelCredentials() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.username=topUser",
                        "io.terrakube.executor.redis.password=topPass",
                        "io.terrakube.executor.redis.sentinel.master=mymaster",
                        "io.terrakube.executor.redis.sentinel.nodes=10.0.0.1:26379,10.0.0.2:26380",
                        "io.terrakube.executor.redis.sentinel.username=sentinelUser",
                        "io.terrakube.executor.redis.sentinel.password=sentinelPass")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    RedisSentinelConfiguration sentinel = factory.getSentinelConfiguration();
                    assertThat(sentinel).isNotNull();
                    assertThat(sentinel.getMaster().getName()).isEqualTo("mymaster");
                    assertThat(sentinel.getSentinels()).containsExactlyInAnyOrder(
                            new RedisNode("10.0.0.1", 26379), new RedisNode("10.0.0.2", 26380));
                    assertThat(sentinel.getUsername()).isEqualTo("sentinelUser");
                    assertThat(sentinel.getPassword()).isEqualTo(RedisPassword.of("sentinelPass"));
                    assertThat(sentinel.getSentinelUsername()).isNull();
                    assertThat(sentinel.getSentinelPassword()).isEqualTo(RedisPassword.none());
                    assertThat(factory.getClusterConfiguration()).isNull();
                });
    }

    @Test
    void clusterWinsOverSentinelAndKeepsMaxRedirects() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.username=clusterUser",
                        "io.terrakube.executor.redis.password=clusterPass",
                        "io.terrakube.executor.redis.cluster.nodes=10.0.0.1:7000,10.0.0.2:7001",
                        "io.terrakube.executor.redis.cluster.max-redirects=3",
                        "io.terrakube.executor.redis.sentinel.master=mymaster",
                        "io.terrakube.executor.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    RedisClusterConfiguration cluster = factory.getClusterConfiguration();
                    assertThat(cluster).isNotNull();
                    assertThat(cluster.getClusterNodes()).containsExactlyInAnyOrder(
                            new RedisNode("10.0.0.1", 7000), new RedisNode("10.0.0.2", 7001));
                    assertThat(cluster.getMaxRedirects()).isEqualTo(3);
                    assertThat(cluster.getUsername()).isEqualTo("clusterUser");
                    assertThat(cluster.getPassword()).isEqualTo(RedisPassword.of("clusterPass"));
                    assertThat(factory.getSentinelConfiguration()).isNull();
                });
    }

    @Test
    void sslWithTrustStoreLoadsItAsJks(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.ssl=true",
                        "io.terrakube.executor.redis.truststorePath=" + trustStore.getAbsolutePath(),
                        "io.terrakube.executor.redis.truststorePassword=changeit")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(factory.getClientConfiguration().getSslSocketFactory()).isPresent();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                    KeyStore loaded = context.getBean(SslBundles.class)
                            .getBundle(RedisEnvironmentPostProcessor.SSL_BUNDLE).getStores().getTrustStore();
                    assertThat(loaded.getType()).isEqualToIgnoringCase("JKS");
                });
    }

    @Test
    void sslWithMissingTrustStoreFailsStartup(@TempDir File dir) {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.ssl=true",
                        "io.terrakube.executor.redis.truststorePath=" + new File(dir, "missing.jks").getAbsolutePath(),
                        "io.terrakube.executor.redis.truststorePassword=changeit")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("missing.jks"));
    }

    @Test
    void sslWithWrongTrustStorePasswordFailsStartup(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.ssl=true",
                        "io.terrakube.executor.redis.truststorePath=" + trustStore.getAbsolutePath(),
                        "io.terrakube.executor.redis.truststorePassword=wrong")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("Could not load store from")
                        .rootCause().isInstanceOf(UnrecoverableKeyException.class));
    }

    @Test
    void sslWithoutTrustStoreUsesJvmDefaultTrust() {
        runner.withPropertyValues("io.terrakube.executor.redis.ssl=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.ssl.bundle")).isEmpty();
                });
    }

    @Test
    void redisTemplateKeepsDefaultJdkSerializers() {
        runner.run(context -> {
            @SuppressWarnings("unchecked")
            RedisTemplate<String, Object> template = context.getBean("redisTemplate", RedisTemplate.class);
            assertThat(template.getConnectionFactory()).isInstanceOf(JedisConnectionFactory.class);
            assertThat(template.getKeySerializer()).isInstanceOf(JdkSerializationRedisSerializer.class);
            assertThat(template.getValueSerializer()).isInstanceOf(JdkSerializationRedisSerializer.class);
            assertThat(template.getHashKeySerializer()).isInstanceOf(JdkSerializationRedisSerializer.class);
            assertThat(template.getHashValueSerializer()).isInstanceOf(JdkSerializationRedisSerializer.class);
        });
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
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.host")).isEqualTo("env-redis");
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.port")).isEqualTo("6390");
                });
    }

    @Test
    void springApplicationRegistersThePostProcessorAndBuildsAJedisFactory() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("TerrakubeRedisHostname=wired-redis", "TerrakubeRedisPort=6391",
                        "TerrakubeRedisPassword=wiredPass")
                .run()) {
            assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(JedisConnectionFactory.class);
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
        assertThat(environment.getPropertySources().get(RedisEnvironmentPostProcessor.PROPERTY_SOURCE_NAME)
                .getProperty("spring.data.redis.password")).isEqualTo("${io.terrakube.executor.redis.password:}");
    }

    @Test
    void hostnameVerificationAppliesToSentinelAndCluster() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.ssl=true",
                        "io.terrakube.executor.redis.sentinel.master=mymaster",
                        "io.terrakube.executor.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> assertThat(endpointIdentification(context.getBean(JedisConnectionFactory.class)))
                        .isEqualTo("HTTPS"));
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.ssl=true",
                        "io.terrakube.executor.redis.cluster.nodes=10.0.0.1:7000",
                        "io.terrakube.executor.redis.cluster.max-redirects=5")
                .run(context -> {
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getClusterConfiguration()).isNotNull();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                });
    }

    @Test
    void nativeConnectionKeysFromOtherSourcesFailStartup() {
        runner.withPropertyValues("spring.data.redis.url=rediss://user:pw@other-host:6380")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.url is set")
                        .hasMessageContaining("TerrakubeRedis*")
                        .hasMessageNotContaining("other-host"));
        runner.withPropertyValues("spring.data.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.sentinel is set"));
        runner.withPropertyValues("spring.data.redis.cluster.max-redirects=3")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.cluster is set"));
    }

    @Test
    void nativeConnectionKeysFromEnvironmentVariablesFailStartup() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("SPRING_DATA_REDIS_URL", "redis://other-host:6379")));
        RedisEnvironmentPostProcessor processor = new RedisEnvironmentPostProcessor(Supplier::get);
        SpringApplication application = new SpringApplication();
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment, application))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.data.redis.url is set in 'systemEnvironment'");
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
    void sentinelNodesStayStrictHostAndPort() {
        for (String node : new String[] { "[::1]:26379", "::1:26379", ":26379", "sentinel:26379:1" }) {
            runner.withPropertyValues("io.terrakube.executor.redis.sentinel.master=mymaster", "io.terrakube.executor.redis.sentinel.nodes=" + node)
                    .run(context -> assertThat(context).hasFailed().getFailure()
                            .hasMessage("Invalid Redis node at position 1 of io.terrakube.executor.redis.sentinel.nodes"
                                    + " (TerrakubeRedisSentinelNodes): expected host:port"));
        }
    }

    @Test
    void clusterNodesAreParsedAsTheHandWrittenFactoryDid() {
        runner.withPropertyValues(
                        "io.terrakube.executor.redis.cluster.nodes=redis-a,redis-b:7001,[::1],[fd00::2]:7002,fd00::3:7003")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RedisClusterConfiguration cluster = context.getBean(JedisConnectionFactory.class)
                            .getClusterConfiguration();
                    List<RedisNode> legacy = List.copyOf(new RedisClusterConfiguration(List.of(
                            "redis-a", "redis-b:7001", "[::1]", "[fd00::2]:7002", "fd00::3:7003")).getClusterNodes());
                    assertThat(cluster.getClusterNodes()).containsExactlyInAnyOrderElementsOf(legacy);
                    assertThat(cluster.getClusterNodes()).containsExactlyInAnyOrder(
                            new RedisNode("redis-a", 6379), new RedisNode("redis-b", 7001),
                            new RedisNode("::1", 6379), new RedisNode("fd00::2", 7002),
                            new RedisNode("fd00::3", 7003));
                });
    }

    @Test
    void nodePortsMustBeInRange() {
        for (String property : new String[] { "cluster.nodes", "sentinel.nodes" }) {
            for (String node : new String[] { "redis:0", "redis:65536", "redis:99999" }) {
                runner.withPropertyValues("io.terrakube.executor.redis.sentinel.master=mymaster", "io.terrakube.executor.redis." + property + "=" + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageStartingWith("Invalid Redis node at position 1 of io.terrakube.executor.redis." + property)
                                .hasMessageNotContaining(node));
            }
        }
    }

    @Test
    void urlsInNodeListsAreRejectedWithoutEchoingThem() {
        for (String property : new String[] { "cluster.nodes", "sentinel.nodes" }) {
            for (String node : new String[] { "redis://:s3cr3t@redis-host:6379", "rediss://user:s3cr3t@redis-host",
                    "user:s3cr3t@redis-host:6379" }) {
                runner.withPropertyValues("io.terrakube.executor.redis.sentinel.master=mymaster", "io.terrakube.executor.redis." + property + "=ok-host:6379," + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageContaining("at position 2 of io.terrakube.executor.redis." + property)
                                .hasMessageContaining("not a URL")
                                .hasMessageNotContaining("s3cr3t")
                                .hasMessageNotContaining("redis-host"));
            }
        }
    }

    @Test
    void nonPositiveMaxRedirectsUseSpringDataDefault() {
        for (String maxRedirects : new String[] { "0", "-1" }) {
            runner.withPropertyValues("io.terrakube.executor.redis.cluster.nodes=10.0.0.1:7000", "io.terrakube.executor.redis.cluster.max-redirects=" + maxRedirects)
                    .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                            .getClusterConfiguration().getMaxRedirects()).isNull());
        }
        runner.withPropertyValues("io.terrakube.executor.redis.cluster.nodes=10.0.0.1:7000", "io.terrakube.executor.redis.cluster.max-redirects=7")
                .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                        .getClusterConfiguration().getMaxRedirects()).isEqualTo(7));
    }

    @Test
    void runsJustBeforeTheSecretPostProcessor() {
        assertThat(new RedisEnvironmentPostProcessor(Supplier::get).getOrder())
                .isLessThan(new ExecutorSecretEnvironmentPostProcessor().getOrder());
    }

    private static String endpointIdentification(JedisConnectionFactory factory) {
        return factory.getClientConfiguration().getSslParameters().orElseThrow().getEndpointIdentificationAlgorithm();
    }

    static File writeTrustStore(File dir, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("JKS");
        store.load(null, null);
        File file = new File(dir, "truststore.jks");
        try (OutputStream out = new FileOutputStream(file)) {
            store.store(out, password.toCharArray());
        }
        return file;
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
