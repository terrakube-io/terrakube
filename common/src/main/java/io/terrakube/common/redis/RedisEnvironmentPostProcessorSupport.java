package io.terrakube.common.redis;

import java.time.Duration;
import java.util.ArrayList;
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
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.util.StringUtils;

/**
 * Maps the operator-facing {@code <prefix>.*} Redis properties (and the {@code TerrakubeRedis*} environment
 * variables behind them) onto {@code spring.data.redis.*} and an SSL bundle, so Spring Boot's Redis
 * auto-configuration builds the Jedis connection factory.
 * <p>
 * Kept as code rather than placeholders because Boot switches to sentinel or cluster mode as soon as any
 * {@code spring.data.redis.sentinel.*} or {@code cluster.*} key exists, even an empty one, and because
 * sentinel mode authenticates the master with the Terrakube sentinel credentials. Passwords are emitted as
 * placeholders, so they resolve at bind time and no second copy of a secret lands in the environment.
 * <p>
 * Each application registers a subclass in its {@code META-INF/spring.factories}; this module registers
 * nothing, so an application that does not register one does not get the mapping.
 */
public abstract class RedisEnvironmentPostProcessorSupport implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_SOURCE_NAME = "terrakubeRedis";
    static final String SSL_BUNDLE = "terrakube-redis";
    static final String AWS_IAM_AUTH_ENABLED = "terrakube.redis.aws-iam-auth.enabled";
    static final String AWS_IAM_AUTH_USERNAME = "terrakube.redis.aws-iam-auth.username";
    static final String AWS_IAM_AUTH_CACHE_NAME = "terrakube.redis.aws-iam-auth.cache-name";
    static final String AWS_IAM_AUTH_REGION = "terrakube.redis.aws-iam-auth.region";
    static final String AWS_IAM_AUTH_SERVERLESS = "terrakube.redis.aws-iam-auth.serverless";
    private static final String SENTINEL = "sentinel";
    private static final String STANDALONE = "standalone";

    private final Log log;
    private final String prefix;
    private final boolean poolSettings;
    private final int order;

    /**
     * @param logFactory   the factory Spring Boot hands environment post-processors
     * @param prefix       the operator-facing property prefix, e.g. {@code io.terrakube.api.redis}
     * @param poolSettings whether {@code <prefix>.pool.max-total} and {@code <prefix>.pool.max-wait} are mapped
     *                     onto the Jedis pool; without them the pool keeps Spring Boot's defaults
     * @param order        the post-processor order
     */
    protected RedisEnvironmentPostProcessorSupport(DeferredLogFactory logFactory, String prefix, boolean poolSettings,
            int order) {
        this.log = logFactory.getLog(getClass());
        this.prefix = prefix;
        this.poolSettings = poolSettings;
        this.order = order;
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getPropertySources().contains(PROPERTY_SOURCE_NAME)) {
            return;
        }
        rejectNativeConnectionKeys(environment);
        Binder binder = Binder.get(environment);
        Map<String, Object> redis = new LinkedHashMap<>();
        // Terrakube has always used Jedis (LogsService relies on JedisConnectionFactory), and lettuce-core is
        // on the classpath too.
        redis.put("spring.data.redis.client-type", "jedis");
        redis.put("spring.data.redis.database", 0);

        if (poolSettings) {
            int maxTotal = binder.bind(prefix + ".pool.max-total", Integer.class).orElse(64);
            redis.put("spring.data.redis.jedis.pool.max-active", maxTotal);
            redis.put("spring.data.redis.jedis.pool.max-idle", maxTotal);
            redis.put("spring.data.redis.jedis.pool.max-wait",
                    binder.bind(prefix + ".pool.max-wait", Duration.class).orElse(Duration.ofSeconds(5)));
        }

        String mode = putMode(binder, redis);
        if (STANDALONE.equals(mode)) {
            // Placeholders, so an unset host or port only fails when the connection factory is actually built.
            // Only standalone mode reads them: Boot's port is an int, and cluster and sentinel deployments may
            // leave TerrakubeRedisPort blank, which the hand-written factories never read in those modes.
            redis.put("spring.data.redis.host", "${" + prefix + ".hostname}");
            redis.put("spring.data.redis.port", "${" + prefix + ".port}");
        }
        boolean awsIamAuth = putCredentials(binder, redis, mode);

        // ElastiCache IAM authentication requires in-transit TLS encryption.
        boolean ssl = awsIamAuth || binder.bind(prefix + ".ssl", Boolean.class).orElse(false);
        String truststorePath = putSsl(binder, redis, ssl);

        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, redis));
        String trustStore = "";
        if (ssl) {
            trustStore = ", trust store " + (truststorePath != null ? truststorePath : "JVM default");
        }
        String iamAuthLog = awsIamAuth ? ", awsIamAuth true" : "";
        log.info("Redis connection: mode " + mode + ", ssl " + ssl + trustStore + iamAuthLog);
    }

    private boolean putCredentials(Binder binder, Map<String, Object> redis, String mode) {
        // Sentinel mode has always sent the sentinel credentials to the master and nothing to the sentinels.
        String credentials = SENTINEL.equals(mode) ? prefix + "." + SENTINEL : prefix;
        boolean awsIamAuth = binder.bind(prefix + ".aws-iam-auth", Boolean.class).orElse(false);
        if (!awsIamAuth) {
            // The hand-written factories sent no username when it was blank, e.g. whitespace from a Kubernetes
            // Secret; Spring Data only skips an empty one. A username is not a secret, so it is mapped as a value.
            String username = binder.bind(credentials + ".username", String.class).orElse(null);
            redis.put("spring.data.redis.username", StringUtils.hasText(username) ? username : "");
            redis.put("spring.data.redis.password", "${" + credentials + ".password:}");
            redis.put(AWS_IAM_AUTH_ENABLED, false);
            return false;
        }

        String awsUsername = binder.bind(credentials + ".username", String.class).orElse(null);
        if (!StringUtils.hasText(awsUsername)) {
            throw new IllegalStateException("AWS IAM authentication for Redis requires " + credentials
                    + ".username (TerrakubeRedisUsername) to be set to the ElastiCache IAM user ID.");
        }
        String awsCacheName = binder.bind(prefix + ".aws-cache-name", String.class).orElse(null);
        if (!StringUtils.hasText(awsCacheName)) {
            throw new IllegalStateException("AWS IAM authentication for Redis requires " + prefix
                    + ".aws-cache-name (TerrakubeRedisAwsCacheName) to be set to the ElastiCache replication "
                    + "group ID or serverless cache name.");
        }
        String awsRegion = binder.bind(prefix + ".aws-region", String.class).orElse("");
        boolean awsServerless = binder.bind(prefix + ".aws-serverless", Boolean.class).orElse(false);

        redis.put("spring.data.redis.username", awsUsername.trim());
        redis.put("spring.data.redis.password", "");
        redis.put(AWS_IAM_AUTH_ENABLED, true);
        redis.put(AWS_IAM_AUTH_USERNAME, awsUsername.trim());
        redis.put(AWS_IAM_AUTH_CACHE_NAME, awsCacheName.trim());
        redis.put(AWS_IAM_AUTH_REGION, StringUtils.hasText(awsRegion) ? awsRegion.trim() : "");
        redis.put(AWS_IAM_AUTH_SERVERLESS, awsServerless);
        return true;
    }

    private String putSsl(Binder binder, Map<String, Object> redis, boolean ssl) {
        String truststorePath = binder.bind(prefix + ".truststore-path", String.class).orElse(null);
        boolean customTrustStore = ssl && StringUtils.hasText(truststorePath);
        redis.put("spring.data.redis.ssl.enabled", ssl);
        if (customTrustStore) {
            String bundle = "spring.ssl.bundle.jks." + SSL_BUNDLE + ".truststore.";
            redis.put("spring.data.redis.ssl.bundle", SSL_BUNDLE);
            redis.put(bundle + "location", truststorePath);
            // Kebab-case first: Boot resolves a kebab-case placeholder with relaxed binding (truststore-password,
            // truststorePassword, *_REDIS_TRUSTSTORE_PASSWORD), as the old @ConfigurationProperties did, but a
            // camelCase one only by its exact name. The camelCase fallback covers an environment without Boot's
            // attached property source; it is the name application.properties and the executor secrets use.
            redis.put(bundle + "password",
                    "${" + prefix + ".truststore-password:${" + prefix + ".truststorePassword:}}");
            redis.put(bundle + "type", "JKS");
            return truststorePath;
        }
        // No bundle means the JVM default trust store, whatever another property source says.
        redis.put("spring.data.redis.ssl.bundle", "");
        return null;
    }

    /** Puts the cluster or sentinel keys, if either is configured, and returns the mode for the log line. */
    private String putMode(Binder binder, Map<String, Object> redis) {
        List<String> clusterNodes = nodes(binder, "cluster.nodes", "TerrakubeRedisClusterNodes", true);
        if (!clusterNodes.isEmpty()) {
            redis.put("spring.data.redis.cluster.nodes", String.join(",", clusterNodes));
            // Spring Data passes this to Jedis as the number of attempts, and Jedis refuses anything below 1.
            // The shipped default is 0, so 0 or less means "not set" and Spring Data's default (5) applies.
            Integer maxRedirects = binder.bind(prefix + ".cluster.max-redirects", Integer.class).orElse(null);
            if (maxRedirects != null && maxRedirects > 0) {
                redis.put("spring.data.redis.cluster.max-redirects", maxRedirects);
            }
            return "cluster";
        }
        // Sentinel nodes are only parsed when a master selects sentinel mode, so a stale value left in
        // TerrakubeRedisSentinelNodes cannot stop a standalone deployment from starting.
        String sentinelMaster = binder.bind(prefix + ".sentinel.master", String.class).orElse(null);
        if (!StringUtils.hasText(sentinelMaster)) {
            return STANDALONE;
        }
        List<String> sentinelNodes = nodes(binder, "sentinel.nodes", "TerrakubeRedisSentinelNodes", false);
        if (!sentinelNodes.isEmpty()) {
            redis.put("spring.data.redis.sentinel.master", sentinelMaster);
            redis.put("spring.data.redis.sentinel.nodes", String.join(",", sentinelNodes));
            return SENTINEL;
        }
        return STANDALONE;
    }

    /**
     * The old wiring never read Boot's own connection keys. A URL, sentinel, cluster or master/replica key
     * from another property source would silently change the server or the mode, so refuse to start.
     * They cannot be blanked instead: Boot parses an empty URL, and any nested key creates the mode.
     */
    private void rejectNativeConnectionKeys(ConfigurableEnvironment environment) {
        for (String key : List.of("url", SENTINEL, "cluster", "masterreplica")) {
            ConfigurationPropertyName name = ConfigurationPropertyName.of("spring.data.redis." + key);
            for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
                if (source.getConfigurationProperty(name) != null
                        || source.containsDescendantOf(name) == ConfigurationPropertyState.PRESENT) {
                    // Name only: a property source's toString can include its values, e.g. a URL password.
                    String origin = (source.getUnderlyingSource() instanceof PropertySource<?> propertySource)
                            ? propertySource.getName() : "an unnamed property source";
                    throw new IllegalStateException("spring.data.redis." + key + " is set in '" + origin
                            + "', but the Redis connection is configured only through "
                            + prefix + ".* (TerrakubeRedis* environment variables). Remove spring.data.redis." + key
                            + ".");
                }
            }
        }
    }

    /**
     * Returns the nodes as {@code host:port}, which Boot splits at the last colon, so an IPv6 host comes
     * through without brackets. Cluster nodes are parsed as the hand-written factory parsed them
     * ({@link RedisNode#fromString}): a bare host gets port 6379 and IPv6 brackets are stripped. Sentinel
     * nodes must be exactly {@code host:port}, the only form the hand-written factory used. Errors give the
     * entry's position, never the entry itself: a pasted URL or {@code user:password} would leak a secret.
     */
    private List<String> nodes(Binder binder, String property, String envVar, boolean cluster) {
        String name = prefix + "." + property;
        List<String> entries = binder.bind(name, Bindable.listOf(String.class)).orElse(List.of());
        List<String> nodes = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            String node = entries.get(i);
            if (!StringUtils.hasText(node)) {
                continue;
            }
            String invalid = "Invalid Redis node at position " + (i + 1) + " of " + name + " (" + envVar + "): ";
            if (node.contains("/") || node.contains("@")) {
                throw new IllegalStateException(invalid + "expected host:port, not a URL");
            }
            RedisNode parsed = cluster ? clusterNode(node, invalid) : sentinelNode(node, invalid);
            String host = parsed.getHost();
            int port = parsed.getPortOr(RedisNode.DEFAULT_PORT);
            if (!StringUtils.hasText(host) || port < 1 || port > 65535) {
                throw new IllegalStateException(invalid + "expected a host and a port between 1 and 65535");
            }
            nodes.add(host + ":" + port);
        }
        return nodes;
    }

    private static RedisNode clusterNode(String node, String invalid) {
        try {
            return RedisNode.fromString(node);
        } catch (IllegalArgumentException _) {
            throw new IllegalStateException(invalid + "expected host or host:port");
        }
    }

    private static RedisNode sentinelNode(String node, String invalid) {
        int separator = node.indexOf(':');
        if (separator <= 0 || separator != node.lastIndexOf(':')
                || !node.substring(separator + 1).matches("\\d{1,5}")) {
            throw new IllegalStateException(invalid + "expected host:port");
        }
        return new RedisNode(node.substring(0, separator), Integer.parseInt(node.substring(separator + 1)));
    }
}
