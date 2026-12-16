package io.terrakube.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.commons.logging.Log;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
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
import redis.clients.jedis.DefaultJedisClientConfig;
import software.amazon.awssdk.regions.Region;

/**
 * Proves that the operator-facing {@code <prefix>.*} properties produce the same Jedis connection factory
 * through Spring Boot's auto-configuration as the hand-written factories of the API and executor did. The
 * applications' own tests prove their prefix, pool flag, order and {@code spring.factories} registration.
 */
class RedisEnvironmentPostProcessorSupportTest {

    private static final String PREFIX = "io.terrakube.test.redis";

    private final ApplicationContextRunner runner = runner(true);

    private static ApplicationContextRunner runner(boolean poolSettings) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(TestRedisConfiguration.class, NoStartup.class)
                .withPropertyValues(
                        PREFIX + ".hostname=redis.example",
                        PREFIX + ".port=6380",
                        PREFIX + ".username=",
                        PREFIX + ".password=",
                        PREFIX + ".ssl=false",
                        PREFIX + ".truststorePath=",
                        PREFIX + ".truststorePassword=",
                        PREFIX + ".cluster.nodes=",
                        PREFIX + ".cluster.max-redirects=0",
                        PREFIX + ".sentinel.master=",
                        PREFIX + ".sentinel.nodes=",
                        PREFIX + ".sentinel.username=",
                        PREFIX + ".sentinel.password=")
                .withInitializer(context -> new TestPostProcessor(poolSettings)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()));
    }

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
                        PREFIX + ".username=redisUser",
                        PREFIX + ".password=redisPass",
                        PREFIX + ".pool.max-total=32",
                        PREFIX + ".pool.max-wait=7s")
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
    void withoutPoolSettingsTheFactoryKeepsJedisDefaults() {
        runner(false).withPropertyValues(
                        PREFIX + ".timeout=10000",
                        PREFIX + ".pool.max-total=32",
                        PREFIX + ".pool.max-wait=7s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getPropertySources()
                            .get(RedisEnvironmentPostProcessorSupport.PROPERTY_SOURCE_NAME)
                            .containsProperty("spring.data.redis.jedis.pool.max-active")).isFalse();

                    // The hand-written executor factory used JedisClientConfiguration's defaults: pooled, 8
                    // connections, no wait limit, 2s timeouts. <prefix>.timeout was never a client setting.
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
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
    void sentinelAuthenticatesTheMasterWithSentinelCredentials() {
        runner.withPropertyValues(
                        PREFIX + ".username=topUser",
                        PREFIX + ".password=topPass",
                        PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379,10.0.0.2:26380",
                        PREFIX + ".sentinel.username=sentinelUser",
                        PREFIX + ".sentinel.password=sentinelPass")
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
        runner.withPropertyValues(PREFIX + ".sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getSentinelConfiguration()).isNull();
                    assertThat(factory.getStandaloneConfiguration().getHostName()).isEqualTo("redis.example");
                });
    }

    @Test
    void clusterWinsOverSentinel() {
        runner.withPropertyValues(
                        PREFIX + ".username=clusterUser",
                        PREFIX + ".password=clusterPass",
                        PREFIX + ".cluster.nodes=10.0.0.1:7000,10.0.0.2:7001",
                        PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379")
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
    void clusterWinsOverSentinelAndKeepsMaxRedirects() {
        runner.withPropertyValues(
                        PREFIX + ".cluster.nodes=10.0.0.1:7000,10.0.0.2:7001",
                        PREFIX + ".cluster.max-redirects=3",
                        PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getClusterConfiguration().getMaxRedirects()).isEqualTo(3);
                    assertThat(factory.getSentinelConfiguration()).isNull();
                });
    }

    @Test
    void clusterWithoutMaxRedirectsUsesSpringDataDefault() {
        runner.withPropertyValues(
                        PREFIX + ".cluster.nodes=10.0.0.1:7000",
                        PREFIX + ".cluster.max-redirects=")
                .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                        .getClusterConfiguration().getMaxRedirects()).isNull());
    }

    @Test
    void sslWithTrustStoreLoadsItAsJks(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".truststorePath=" + trustStore.getAbsolutePath(),
                        PREFIX + ".truststorePassword=changeit")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(factory.getClientConfiguration().getSslSocketFactory()).isPresent();
                    assertThat(endpointIdentification(factory)).isEqualTo("HTTPS");
                    KeyStore loaded = context.getBean(SslBundles.class)
                            .getBundle(RedisEnvironmentPostProcessorSupport.SSL_BUNDLE).getStores().getTrustStore();
                    assertThat(loaded.getType()).isEqualToIgnoringCase("JKS");
                });
    }

    @Test
    void sslWithMissingTrustStoreFailsStartup(@TempDir File dir) {
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".truststorePath=" + new File(dir, "missing.jks").getAbsolutePath(),
                        PREFIX + ".truststorePassword=changeit")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("missing.jks"));
    }

    @Test
    void sslWithWrongTrustStorePasswordFailsStartup(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".truststorePath=" + trustStore.getAbsolutePath(),
                        PREFIX + ".truststorePassword=wrong")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("Could not load store from")
                        .rootCause().isInstanceOf(UnrecoverableKeyException.class));
    }

    @Test
    void sslWithoutTrustStoreUsesJvmDefaultTrust() {
        runner.withPropertyValues(PREFIX + ".ssl=true")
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
                        PREFIX + ".truststorePath=" + new File(dir, "missing.jks").getAbsolutePath())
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
    void hostnameVerificationAppliesToSentinelAndCluster() {
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379")
                .run(context -> assertThat(endpointIdentification(context.getBean(JedisConnectionFactory.class)))
                        .isEqualTo("HTTPS"));
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".cluster.nodes=10.0.0.1:7000",
                        PREFIX + ".cluster.max-redirects=5")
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
                        .hasMessageContaining("configured only through " + PREFIX + ".* (TerrakubeRedis*")
                        .hasMessageNotContaining("other-host"));
        runner.withPropertyValues("spring.data.redis.url=rediss://user:pw@other-host:6380")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.url is set")
                        .hasMessageNotContaining("other-host")
                        .hasMessageNotContaining("pw@"));
        runner.withPropertyValues("spring.data.redis.sentinel.master=elsewhere")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.sentinel is set"));
        runner.withPropertyValues("spring.data.redis.sentinel.nodes=10.0.0.1:26379")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.sentinel is set"));
        runner.withPropertyValues("spring.data.redis.cluster.nodes=10.0.0.1:7000")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.cluster is set"));
        runner.withPropertyValues("spring.data.redis.cluster.max-redirects=3")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("spring.data.redis.cluster is set"));
    }

    @Test
    void nativeConnectionKeysFromEnvironmentVariablesFailStartup() {
        TestPostProcessor processor = new TestPostProcessor(true);
        SpringApplication application = new SpringApplication();

        StandardEnvironment sentinel = environmentWithVariables(Map.of("SPRING_DATA_REDIS_SENTINEL_MASTER", "elsewhere"));
        assertThatThrownBy(() -> processor.postProcessEnvironment(sentinel, application))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.data.redis.sentinel is set");

        StandardEnvironment url = environmentWithVariables(Map.of("SPRING_DATA_REDIS_URL", "redis://other-host:6379"));
        assertThatThrownBy(() -> processor.postProcessEnvironment(url, application))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.data.redis.url is set in 'systemEnvironment'")
                .hasMessageNotContaining("other-host");
    }

    @Test
    void malformedSentinelNodeFailsWithItsPosition() {
        runner.withPropertyValues(
                        PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379,sentinel-without-port")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessage("Invalid Redis node at position 2 of " + PREFIX + ".sentinel.nodes"
                                + " (TerrakubeRedisSentinelNodes): expected host:port"));
    }

    @Test
    void sentinelNodesStayStrictHostAndPort() {
        for (String node : new String[] { "[::1]:26379", "::1:26379", ":26379", "sentinel:26379:1" }) {
            runner.withPropertyValues(PREFIX + ".sentinel.master=mymaster", PREFIX + ".sentinel.nodes=" + node)
                    .run(context -> assertThat(context).hasFailed().getFailure()
                            .hasMessage("Invalid Redis node at position 1 of " + PREFIX + ".sentinel.nodes"
                                    + " (TerrakubeRedisSentinelNodes): expected host:port"));
        }
    }

    @Test
    void clusterNodesAreParsedAsTheHandWrittenFactoryDid() {
        runner.withPropertyValues(
                        PREFIX + ".cluster.nodes=redis-a,redis-b:7001,[::1],[fd00::2]:7002,fd00::3:7003")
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
    void malformedClusterNodeFailsWithItsPosition() {
        runner.withPropertyValues(PREFIX + ".cluster.nodes=redis-a:7000,redis-b:port")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessage("Invalid Redis node at position 2 of " + PREFIX + ".cluster.nodes"
                                + " (TerrakubeRedisClusterNodes): expected host or host:port"));
    }

    @Test
    void nodePortsMustBeInRange() {
        for (String property : new String[] { "cluster.nodes", "sentinel.nodes" }) {
            for (String node : new String[] { "redis:0", "redis:65536", "redis:99999" }) {
                runner.withPropertyValues(PREFIX + ".sentinel.master=mymaster", PREFIX + "." + property + "=" + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageStartingWith("Invalid Redis node at position 1 of " + PREFIX + "." + property)
                                .hasMessageNotContaining(node));
            }
        }
    }

    @Test
    void urlsInNodeListsAreRejectedWithoutEchoingThem() {
        for (String property : new String[] { "cluster.nodes", "sentinel.nodes" }) {
            for (String node : new String[] { "redis://:s3cr3t@redis-host:6379", "rediss://user:s3cr3t@redis-host",
                    "user:s3cr3t@redis-host:6379" }) {
                runner.withPropertyValues(PREFIX + ".sentinel.master=mymaster", PREFIX + "." + property + "=ok-host:6379," + node)
                        .run(context -> assertThat(context).hasFailed().getFailure()
                                .hasMessageContaining("at position 2 of " + PREFIX + "." + property)
                                .hasMessageContaining("not a URL")
                                .hasMessageNotContaining("s3cr3t")
                                .hasMessageNotContaining("redis-host"));
            }
        }
    }

    @Test
    void nonPositiveMaxRedirectsUseSpringDataDefault() {
        for (String maxRedirects : new String[] { "0", "-1" }) {
            runner.withPropertyValues(PREFIX + ".cluster.nodes=10.0.0.1:7000", PREFIX + ".cluster.max-redirects=" + maxRedirects)
                    .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                            .getClusterConfiguration().getMaxRedirects()).isNull());
        }
        runner.withPropertyValues(PREFIX + ".cluster.nodes=10.0.0.1:7000", PREFIX + ".cluster.max-redirects=7")
                .run(context -> assertThat(context.getBean(JedisConnectionFactory.class)
                        .getClusterConfiguration().getMaxRedirects()).isEqualTo(7));
    }

    @Test
    void passwordsAreEmittedAsPlaceholdersAndAProcessedEnvironmentIsLeftAlone() {
        StandardEnvironment environment = environmentWith(Map.of(
                PREFIX + ".hostname", "redis.example", PREFIX + ".port", "6379", PREFIX + ".password", "secret"));
        TestPostProcessor processor = new TestPostProcessor(true);

        processor.postProcessEnvironment(environment, new SpringApplication());
        var mapped = environment.getPropertySources().get(RedisEnvironmentPostProcessorSupport.PROPERTY_SOURCE_NAME);
        assertThat(mapped.getProperty("spring.data.redis.password")).isEqualTo("${" + PREFIX + ".password:}");
        assertThat(environment.getProperty("spring.data.redis.password")).isEqualTo("secret");

        processor.postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getPropertySources().get(RedisEnvironmentPostProcessorSupport.PROPERTY_SOURCE_NAME))
                .isSameAs(mapped);
    }

    @Test
    void logsTheModeAndTheTrustStoreButNoCredentials() {
        Log log = mock(Log.class);
        TestPostProcessor processor = new TestPostProcessor(destination -> log, false);

        processor.postProcessEnvironment(environmentWith(Map.of(PREFIX + ".password", "secret")), new SpringApplication());
        processor.postProcessEnvironment(environmentWith(Map.of(PREFIX + ".ssl", "true",
                PREFIX + ".sentinel.master", "mymaster", PREFIX + ".sentinel.nodes", "10.0.0.1:26379")),
                new SpringApplication());
        processor.postProcessEnvironment(environmentWith(Map.of(PREFIX + ".ssl", "true",
                PREFIX + ".truststore-path", "/certs/redis.jks", PREFIX + ".cluster.nodes", "10.0.0.1:7000")),
                new SpringApplication());

        verify(log).info("Redis connection: mode standalone, ssl false");
        verify(log).info("Redis connection: mode sentinel, ssl true, trust store JVM default");
        verify(log).info("Redis connection: mode cluster, ssl true, trust store /certs/redis.jks");
    }

    @Test
    void trustStorePasswordAcceptsTheKebabCaseName(@TempDir File dir) throws Exception {
        File trustStore = writeTrustStore(dir, "changeit");
        // The runner sets the camelCase name to empty, as application.properties does without the variable.
        runner.withPropertyValues(
                        PREFIX + ".ssl=true",
                        PREFIX + ".truststore-path=" + trustStore.getAbsolutePath(),
                        PREFIX + ".truststore-password=changeit")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void trustStorePasswordAcceptsTheRelaxedEnvironmentVariable() {
        StandardEnvironment environment = environmentWithVariables(
                Map.of("IO_TERRAKUBE_TEST_REDIS_TRUSTSTORE_PASSWORD", "from-variable"));
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                PREFIX + ".ssl", "true", PREFIX + ".truststore-path", "/certs/redis.jks",
                PREFIX + ".truststorePassword", "")));

        new TestPostProcessor(true).postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("spring.ssl.bundle.jks." + RedisEnvironmentPostProcessorSupport.SSL_BUNDLE
                + ".truststore.password")).isEqualTo("from-variable");
    }

    @Test
    void trustStorePasswordKeepsTheCamelCaseName() {
        StandardEnvironment environment = environmentWith(Map.of(
                PREFIX + ".ssl", "true", PREFIX + ".truststore-path", "/certs/redis.jks",
                PREFIX + ".truststorePassword", "camel"));

        new TestPostProcessor(true).postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("spring.ssl.bundle.jks." + RedisEnvironmentPostProcessorSupport.SSL_BUNDLE
                + ".truststore.password")).isEqualTo("camel");
    }

    @Test
    void clusterAndSentinelStartWithABlankPort() {
        runner.withPropertyValues(PREFIX + ".port=", PREFIX + ".cluster.nodes=10.0.0.1:7000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JedisConnectionFactory.class).getClusterConfiguration()).isNotNull();
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.port")).isNull();
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.host")).isNull();
                });
        runner.withPropertyValues(PREFIX + ".port=", PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=10.0.0.1:26379")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JedisConnectionFactory.class).getSentinelConfiguration()).isNotNull();
                    assertThat(context.getEnvironment().getProperty("spring.data.redis.port")).isNull();
                });
    }

    @Test
    void inactiveSentinelNodesAreNotValidated() {
        // Standalone: no master, so the stale sentinel value is never parsed.
        runner.withPropertyValues(PREFIX + ".sentinel.nodes=sentinel-without-port")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JedisConnectionFactory.class).getStandaloneConfiguration()
                            .getHostName()).isEqualTo("redis.example");
                });
        // Cluster wins before sentinel is looked at, even with a master set.
        runner.withPropertyValues(PREFIX + ".cluster.nodes=10.0.0.1:7000", PREFIX + ".sentinel.master=mymaster",
                        PREFIX + ".sentinel.nodes=sentinel-without-port")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JedisConnectionFactory.class).getClusterConfiguration()).isNotNull();
                });
    }

    @Test
    void blankUsernameSendsNoUsername() {
        // Built by hand: TestPropertyValues would trim the whitespace a Kubernetes Secret can carry.
        StandardEnvironment standalone = environmentWith(Map.of(PREFIX + ".username", "   ",
                PREFIX + ".password", "redisPass"));
        new TestPostProcessor(true).postProcessEnvironment(standalone, new SpringApplication());
        assertThat(standalone.getProperty("spring.data.redis.username")).isEmpty();
        assertThat(standalone.getProperty("spring.data.redis.password")).isEqualTo("redisPass");

        StandardEnvironment sentinel = environmentWith(Map.of(PREFIX + ".sentinel.master", "mymaster",
                PREFIX + ".sentinel.nodes", "10.0.0.1:26379", PREFIX + ".sentinel.username", "\t"));
        new TestPostProcessor(true).postProcessEnvironment(sentinel, new SpringApplication());
        assertThat(sentinel.getProperty("spring.data.redis.username")).isEmpty();

        StandardEnvironment named = environmentWith(Map.of(PREFIX + ".username", "redisUser"));
        new TestPostProcessor(true).postProcessEnvironment(named, new SpringApplication());
        assertThat(named.getProperty("spring.data.redis.username")).isEqualTo("redisUser");
    }

    @Test
    void orderIsTheOneTheSubclassChose() {
        assertThat(new TestPostProcessor(true).getOrder()).isEqualTo(Ordered.LOWEST_PRECEDENCE - 7);
    }

    @Test
    void awsIamAuthConfiguresDynamicCredentialsProviderAndForcesSsl() {
        runner.withPropertyValues(
                        PREFIX + ".aws-iam-auth=true",
                        PREFIX + ".username=terrakube-iam-user",
                        PREFIX + ".password=ignored-static-password",
                        PREFIX + ".aws-cache-name=terrakube-redis-rg",
                        PREFIX + ".aws-region=us-east-1",
                        PREFIX + ".aws-serverless=true",
                        PREFIX + ".ssl=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(factory.getStandaloneConfiguration().getUsername()).isEqualTo("terrakube-iam-user");
                    assertThat(factory.getStandaloneConfiguration().getPassword()).isEqualTo(RedisPassword.none());

                    ElastiCacheAwsIamCredentialsProvider provider =
                            context.getBean(ElastiCacheAwsIamCredentialsProvider.class);
                    assertThat(provider.getUsername()).isEqualTo("terrakube-iam-user");
                    assertThat(provider.getCacheName()).isEqualTo("terrakube-redis-rg");
                    assertThat(provider.getRegion()).isEqualTo(Region.US_EAST_1);
                    assertThat(provider.isServerless()).isTrue();

                    DefaultJedisClientConfig.Builder configBuilder = DefaultJedisClientConfig.builder();
                    factory.getClientConfiguration().getClientConfigCustomizer().orElseThrow()
                            .customize(configBuilder);
                    assertThat(configBuilder.build().getCredentialsProvider()).isSameAs(provider);
                });
    }

    @Test
    void awsIamAuthWorksInClusterMode() {
        runner.withPropertyValues(
                        PREFIX + ".cluster.nodes=clustercfg.my-rg.use1.cache.amazonaws.com:6379",
                        PREFIX + ".aws-iam-auth=true",
                        PREFIX + ".username=terrakube-iam-user",
                        PREFIX + ".aws-cache-name=my-rg",
                        PREFIX + ".aws-region=us-east-1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JedisConnectionFactory factory = context.getBean(JedisConnectionFactory.class);
                    assertThat(factory.getClusterConfiguration()).isNotNull();
                    assertThat(factory.isUseSsl()).isTrue();
                    assertThat(factory.getClientConfiguration().getClientConfigCustomizer()).isPresent();
                });
    }

    @Test
    void awsIamAuthRequiresUsernameAndCacheName() {
        runner.withPropertyValues(
                        PREFIX + ".aws-iam-auth=true",
                        PREFIX + ".aws-cache-name=terrakube-rg")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("TerrakubeRedisUsername"));

        runner.withPropertyValues(
                        PREFIX + ".aws-iam-auth=true",
                        PREFIX + ".username=terrakube-iam-user")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("TerrakubeRedisAwsCacheName"));
    }

    @Test
    void awsIamAuthDisabledDoesNotCreateCredentialsProviderBean() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ElastiCacheAwsIamCredentialsProvider.class);
        });
    }

    private static StandardEnvironment environmentWith(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return environment;
    }

    private static StandardEnvironment environmentWithVariables(Map<String, Object> variables) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        variables));
        return environment;
    }

    private static String endpointIdentification(JedisConnectionFactory factory) {
        return factory.getClientConfiguration().getSslParameters().orElseThrow().getEndpointIdentificationAlgorithm();
    }

    private static File writeTrustStore(File dir, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("JKS");
        store.load(null, null);
        File file = new File(dir, "truststore.jks");
        try (OutputStream out = new FileOutputStream(file)) {
            store.store(out, password.toCharArray());
        }
        return file;
    }

    /** What an application registers in spring.factories, with a prefix of its own. */
    static class TestPostProcessor extends RedisEnvironmentPostProcessorSupport {

        TestPostProcessor(boolean poolSettings) {
            this(Supplier::get, poolSettings);
        }

        TestPostProcessor(DeferredLogFactory logFactory, boolean poolSettings) {
            super(logFactory, PREFIX, poolSettings, Ordered.LOWEST_PRECEDENCE - 7);
        }
    }

    /** What an application declares on top of the shared Redis beans. */
    @Configuration(proxyBeanMethods = false)
    static class TestRedisConfiguration extends RedisConfigurationSupport {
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
