package io.terrakube.api.plugin.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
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
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;

/**
 * Proves that the operator-facing {@code io.terrakube.api.redis.*} properties produce the same Jedis
 * connection factory through Spring Boot's auto-configuration as the hand-written factory did.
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
    void standaloneWithoutCredentialsSendsNoAuth() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
            assertThat(context.getBean(RedisConnectionFactory.class)).isSameAs(factory);

            RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
            assertThat(standalone.getHostName()).isEqualTo("redis.example");
            assertThat(standalone.getPort()).isEqualTo(6380);
            assertThat(standalone.getUsername()).isNullOrEmpty();
            assertThat(standalone.getPassword()).isEqualTo(RedisPassword.none());
            assertThat(factory.getSentinelConfiguration()).isNull();
            assertThat(factory.getClusterConfiguration()).isNull();
            assertThat(factory.isRedisClusterAware()).isFalse();
            assertThat(factory.isUseSsl()).isFalse();
            assertThat(factory.getClientConfiguration().getSslParameters()).isEmpty();
        });
    }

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
    void poolDefaultsToSixtyFourConnectionsAndFiveSecondWait() {
        runner.run(context -> {
            GenericObjectPoolConfig<?> pool = context.getBean(JedisConnectionFactory.class)
                    .getClientConfiguration().getPoolConfig().orElseThrow();
            assertThat(pool.getMaxTotal()).isEqualTo(64);
            assertThat(pool.getMaxIdle()).isEqualTo(64);
            assertThat(pool.getMaxWaitDuration()).isEqualTo(Duration.ofSeconds(5));
        });
    }

    @Test
    void sentinelAuthenticatesTheMasterWithSentinelCredentials() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.username=topUser",
                        "io.terrakube.api.redis.password=topPass",
                        "io.terrakube.api.redis.sentinel.master=mymaster",
                        "io.terrakube.api.redis.sentinel.nodes=10.0.0.1:26379,10.0.0.2:26380",
                        "io.terrakube.api.redis.sentinel.username=sentinelUser",
                        "io.terrakube.api.redis.sentinel.password=sentinelPass")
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
    void sentinelNeedsAMaster() {
        runner.withPropertyValues("io.terrakube.api.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getSentinelConfiguration()).isNull();
                    assertThat(factory.getStandaloneConfiguration().getHostName()).isEqualTo("redis.example");
                });
    }

    @Test
    void clusterWinsOverSentinel() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.username=clusterUser",
                        "io.terrakube.api.redis.password=clusterPass",
                        "io.terrakube.api.redis.cluster.nodes=10.0.0.1:7000,10.0.0.2:7001",
                        "io.terrakube.api.redis.sentinel.master=mymaster",
                        "io.terrakube.api.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    RedisClusterConfiguration cluster = factory.getClusterConfiguration();
                    assertThat(cluster).isNotNull();
                    assertThat(cluster.getClusterNodes()).containsExactlyInAnyOrder(
                            new RedisNode("10.0.0.1", 7000), new RedisNode("10.0.0.2", 7001));
                    // The shipped default of 0 would make Jedis refuse to start; Spring Data's default applies.
                    assertThat(cluster.getMaxRedirects()).isNull();
                    assertThat(cluster.getUsername()).isEqualTo("clusterUser");
                    assertThat(cluster.getPassword()).isEqualTo(RedisPassword.of("clusterPass"));
                    assertThat(factory.getSentinelConfiguration()).isNull();
                    assertThat(factory.isRedisClusterAware()).isTrue();
                });
    }

    @Test
    void clusterWithoutMaxRedirectsUsesSpringDataDefault() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.cluster.nodes=10.0.0.1:7000",
                        "io.terrakube.api.redis.cluster.max-redirects=")
                .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                        .getClusterConfiguration().getMaxRedirects()).isNull());
    }

    @Test
    void sslWithTrustStoreLoadsItAsJks(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.truststorePath=" + trustStore.getAbsolutePath(),
                        "io.terrakube.api.redis.truststorePassword=changeit")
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
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.truststorePath=" + new File(dir, "missing.jks").getAbsolutePath(),
                        "io.terrakube.api.redis.truststorePassword=changeit")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("missing.jks"));
    }

    @Test
    void sslWithWrongTrustStorePasswordFailsStartup(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.truststorePath=" + trustStore.getAbsolutePath(),
                        "io.terrakube.api.redis.truststorePassword=wrong")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("Could not load store from")
                        .rootCause().isInstanceOf(UnrecoverableKeyException.class));
    }

    @Test
    void sslWithoutTrustStoreUsesJvmDefaultTrust() {
        runner.withPropertyValues("io.terrakube.api.redis.ssl=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.ssl.bundle")).isEmpty();
                });
    }

    @Test
    void trustStoreIsIgnoredWhenSslIsOff(@TempDir File dir) {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.truststorePath=" + new File(dir, "missing.jks").getAbsolutePath())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JedisConnectionFactory.class).isUseSsl()).isFalse();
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
    void hostnameVerificationAppliesToSentinelAndCluster() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.sentinel.master=mymaster",
                        "io.terrakube.api.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> assertThat(endpointIdentification(context.getBean(JedisConnectionFactory.class)))
                        .isEqualTo("HTTPS"));
        runner.withPropertyValues(
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.cluster.nodes=10.0.0.1:7000",
                        "io.terrakube.api.redis.cluster.max-redirects=5")
                .run(context -> {
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getClusterConfiguration()).isNotNull();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                });
    }

    @Test
    void nativeConnectionKeysFromOtherSourcesFailStartup() {
        runner.withPropertyValues("spring.data.redis.url=rediss://other-host:6380")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.url is set")
                        .hasMessageContaining("TerrakubeRedis*")
                        .hasMessageNotContaining("other-host"));
        runner.withPropertyValues("spring.data.redis.sentinel.master=elsewhere")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.sentinel is set"));
        runner.withPropertyValues("spring.data.redis.cluster.nodes=10.0.0.1:7000")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.cluster is set"));
    }

    @Test
    void nativeConnectionKeysFromEnvironmentVariablesFailStartup() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("SPRING_DATA_REDIS_SENTINEL_MASTER", "elsewhere")));
        RedisEnvironmentPostProcessor processor = new RedisEnvironmentPostProcessor(Supplier::get);
        SpringApplication application = new SpringApplication();
        assertThatThrownBy(() -> processor.postProcessEnvironment(environment, application))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.data.redis.sentinel is set");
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
    void sentinelNodesStayStrictHostAndPort() {
        for (String node : new String[] { "[::1]:26379", "::1:26379", ":26379", "sentinel:26379:1" }) {
            runner.withPropertyValues("io.terrakube.api.redis.sentinel.master=mymaster", "io.terrakube.api.redis.sentinel.nodes=" + node)
                    .run(context -> assertThat(context).hasFailed().getFailure()
                            .hasMessage("Invalid Redis node at position 1 of io.terrakube.api.redis.sentinel.nodes"
                                    + " (TerrakubeRedisSentinelNodes): expected host:port"));
        }
    }

    @Test
    void clusterNodesAreParsedAsTheHandWrittenFactoryDid() {
        runner.withPropertyValues(
                        "io.terrakube.api.redis.cluster.nodes=redis-a,redis-b:7001,[::1],[fd00::2]:7002,fd00::3:7003")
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
                runner.withPropertyValues("io.terrakube.api.redis.sentinel.master=mymaster", "io.terrakube.api.redis." + property + "=" + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageStartingWith("Invalid Redis node at position 1 of io.terrakube.api.redis." + property)
                                .hasMessageNotContaining(node));
            }
        }
    }

    @Test
    void urlsInNodeListsAreRejectedWithoutEchoingThem() {
        for (String property : new String[] { "cluster.nodes", "sentinel.nodes" }) {
            for (String node : new String[] { "redis://:s3cr3t@redis-host:6379", "rediss://user:s3cr3t@redis-host",
                    "user:s3cr3t@redis-host:6379" }) {
                runner.withPropertyValues("io.terrakube.api.redis.sentinel.master=mymaster", "io.terrakube.api.redis." + property + "=ok-host:6379," + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageContaining("at position 2 of io.terrakube.api.redis." + property)
                                .hasMessageContaining("not a URL")
                                .hasMessageNotContaining("s3cr3t")
                                .hasMessageNotContaining("redis-host"));
            }
        }
    }

    @Test
    void nonPositiveMaxRedirectsUseSpringDataDefault() {
        for (String maxRedirects : new String[] { "0", "-1" }) {
            runner.withPropertyValues("io.terrakube.api.redis.cluster.nodes=10.0.0.1:7000", "io.terrakube.api.redis.cluster.max-redirects=" + maxRedirects)
                    .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                            .getClusterConfiguration().getMaxRedirects()).isNull());
        }
        runner.withPropertyValues("io.terrakube.api.redis.cluster.nodes=10.0.0.1:7000", "io.terrakube.api.redis.cluster.max-redirects=7")
                .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                        .getClusterConfiguration().getMaxRedirects()).isEqualTo(7));
    }

    @Test
    void springApplicationRegistersThePostProcessorAndUsesVirtualThreads() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootWiring.class)
                .web(WebApplicationType.NONE)
                .properties("TerrakubeRedisHostname=wired-redis", "TerrakubeRedisPort=6391",
                        "TerrakubeRedisPassword=wiredPass")
                .run()) {
            assertThat(context.getEnvironment().getPropertySources()
                    .contains(RedisEnvironmentPostProcessor.PROPERTY_SOURCE_NAME)).isTrue();
            assertThat(context.getEnvironment().getProperty("spring.threads.virtual.enabled")).isEqualTo("true");
            assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(JedisConnectionFactory.class);
            assertThat(context.containsBean("redisConnectionFactoryVirtualThreads")).isTrue();
            assertThat(context.containsBean("redisConnectionFactory")).isFalse();
            RedisStandaloneConfiguration standalone = context.getBean(JedisConnectionFactory.class)
                    .getStandaloneConfiguration();
            assertThat(standalone.getHostName()).isEqualTo("wired-redis");
            assertThat(standalone.getPort()).isEqualTo(6391);
            assertThat(standalone.getPassword()).isEqualTo(RedisPassword.of("wiredPass"));
        }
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
