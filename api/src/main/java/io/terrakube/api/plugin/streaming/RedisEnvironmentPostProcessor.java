package io.terrakube.api.plugin.streaming;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.ConfigurationPropertyState;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.util.StringUtils;

/**
 * Maps the operator-facing {@code io.terrakube.api.redis.*} properties (and the {@code TerrakubeRedis*}
 * environment variables behind them) onto {@code spring.data.redis.*} and an SSL bundle, so Spring Boot's
 * Redis auto-configuration builds the Jedis connection factory.
 * <p>
 * Kept as code rather than placeholders because Boot switches to sentinel or cluster mode as soon as any
 * {@code spring.data.redis.sentinel.*} or {@code cluster.*} key exists, even an empty one, and because
 * sentinel mode authenticates the master with the Terrakube sentinel credentials. Passwords are emitted as
 * placeholders, so they resolve at bind time and no second copy of a secret lands in the environment.
 */
public class RedisEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String PROPERTY_SOURCE_NAME = "terrakubeRedis";
    static final String SSL_BUNDLE = "terrakube-redis";
    private static final String PREFIX = "io.terrakube.api.redis";

    private final Log log;

    public RedisEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(RedisEnvironmentPostProcessor.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getPropertySources().contains(PROPERTY_SOURCE_NAME)) {
            return;
        }
        rejectNativeConnectionKeys(environment);
        Binder binder = Binder.get(environment);
        Map<String, Object> redis = new LinkedHashMap<>();
        // LogsService relies on JedisConnectionFactory, and lettuce-core is on the classpath too.
        redis.put("spring.data.redis.client-type", "jedis");
        // Placeholders, so an unset host or port only fails when the connection factory is actually built.
        redis.put("spring.data.redis.host", "${" + PREFIX + ".hostname}");
        redis.put("spring.data.redis.port", "${" + PREFIX + ".port}");
        redis.put("spring.data.redis.database", 0);

        int maxTotal = binder.bind(PREFIX + ".pool.max-total", Integer.class).orElse(64);
        redis.put("spring.data.redis.jedis.pool.max-active", maxTotal);
        redis.put("spring.data.redis.jedis.pool.max-idle", maxTotal);
        redis.put("spring.data.redis.jedis.pool.max-wait",
                binder.bind(PREFIX + ".pool.max-wait", Duration.class).orElse(Duration.ofSeconds(5)));

        List<String> clusterNodes = nodes(binder, "cluster.nodes", "TerrakubeRedisClusterNodes");
        List<String> sentinelNodes = nodes(binder, "sentinel.nodes", "TerrakubeRedisSentinelNodes");
        String sentinelMaster = binder.bind(PREFIX + ".sentinel.master", String.class).orElse(null);
        String mode;
        if (!clusterNodes.isEmpty()) {
            mode = "cluster";
            redis.put("spring.data.redis.cluster.nodes", String.join(",", clusterNodes));
            binder.bind(PREFIX + ".cluster.max-redirects", Integer.class)
                    .ifBound(maxRedirects -> redis.put("spring.data.redis.cluster.max-redirects", maxRedirects));
        } else if (!sentinelNodes.isEmpty() && StringUtils.hasText(sentinelMaster)) {
            mode = "sentinel";
            redis.put("spring.data.redis.sentinel.master", sentinelMaster);
            redis.put("spring.data.redis.sentinel.nodes", String.join(",", sentinelNodes));
        } else {
            mode = "standalone";
        }

        // Sentinel mode has always sent the sentinel credentials to the master and nothing to the sentinels.
        String credentials = "sentinel".equals(mode) ? PREFIX + ".sentinel" : PREFIX;
        redis.put("spring.data.redis.username", "${" + credentials + ".username:}");
        redis.put("spring.data.redis.password", "${" + credentials + ".password:}");

        boolean ssl = binder.bind(PREFIX + ".ssl", Boolean.class).orElse(false);
        String truststorePath = binder.bind(PREFIX + ".truststore-path", String.class).orElse(null);
        boolean customTrustStore = ssl && StringUtils.hasText(truststorePath);
        redis.put("spring.data.redis.ssl.enabled", ssl);
        if (customTrustStore) {
            String bundle = "spring.ssl.bundle.jks." + SSL_BUNDLE + ".truststore.";
            redis.put("spring.data.redis.ssl.bundle", SSL_BUNDLE);
            redis.put(bundle + "location", truststorePath);
            redis.put(bundle + "password", "${" + PREFIX + ".truststorePassword:}");
            redis.put(bundle + "type", "JKS");
        } else {
            // No bundle means the JVM default trust store, whatever another property source says.
            redis.put("spring.data.redis.ssl.bundle", "");
        }

        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, redis));
        log.info("Redis connection: mode " + mode + ", ssl " + ssl
                + (ssl ? ", trust store " + (customTrustStore ? truststorePath : "JVM default") : ""));
    }

    /**
     * The old wiring never read Boot's own connection keys. A URL, sentinel, cluster or master/replica key
     * from another property source would silently change the server or the mode, so refuse to start.
     * They cannot be blanked instead: Boot parses an empty URL, and any nested key creates the mode.
     */
    private static void rejectNativeConnectionKeys(ConfigurableEnvironment environment) {
        for (String key : List.of("url", "sentinel", "cluster", "masterreplica")) {
            ConfigurationPropertyName name = ConfigurationPropertyName.of("spring.data.redis." + key);
            for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
                if (source.getConfigurationProperty(name) != null
                        || source.containsDescendantOf(name) == ConfigurationPropertyState.PRESENT) {
                    // Name only: a property source's toString can include its values, e.g. a URL password.
                    Object origin = source.getUnderlyingSource();
                    throw new IllegalStateException("spring.data.redis." + key + " is set in '"
                            + (origin instanceof PropertySource<?> propertySource ? propertySource.getName() : origin)
                            + "', but the Redis connection is configured only through "
                            + PREFIX + ".* (TerrakubeRedis* environment variables). Remove spring.data.redis." + key
                            + ".");
                }
            }
        }
    }

    private static List<String> nodes(Binder binder, String property, String envVar) {
        String name = PREFIX + "." + property;
        List<String> nodes = binder.bind(name, Bindable.listOf(String.class)).orElse(List.of()).stream()
                .filter(StringUtils::hasText)
                .toList();
        for (String node : nodes) {
            int separator = node.lastIndexOf(':');
            if (separator <= 0 || !node.substring(separator + 1).matches("\\d{1,5}")) {
                throw new IllegalStateException("Invalid Redis node '" + node + "' in " + name + " (" + envVar
                        + "): expected host:port");
            }
        }
        return nodes;
    }
}
