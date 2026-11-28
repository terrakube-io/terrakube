package io.terrakube.api.plugin.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisClientConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Runs the auto-configured connection factory against real Redis: no AUTH is sent when no password is
 * configured (Redis rejects AUTH when it has none), the password is sent when one is, and data written by
 * the new template stays readable by a template built the way the hand-written configuration built it,
 * as during a rolling upgrade where old and new pods share Redis. Over TLS, the server hostname is verified.
 */
@Testcontainers
class RedisAutoConfigurationIntegrationTest {

    private static final String PASSWORD = "s3cret-pass";

    @Container
    private static final GenericContainer<?> openRedis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Container
    private static final GenericContainer<?> securedRedis = new GenericContainer<>("redis:7-alpine")
            .withCommand("redis-server", "--requirepass", PASSWORD)
            .withExposedPorts(6379);

    private ApplicationContextRunner runner(GenericContainer<?> redis, String password) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(StreamingConfiguration.class)
                .withPropertyValues(
                        "io.terrakube.api.redis.hostname=" + redis.getHost(),
                        "io.terrakube.api.redis.port=" + redis.getMappedPort(6379),
                        "io.terrakube.api.redis.username=",
                        "io.terrakube.api.redis.password=" + password,
                        "io.terrakube.api.redis.ssl=false")
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()));
    }

    @Test
    void noPasswordSendsNoAuth() {
        runner(openRedis, "").run(context -> {
            assertThat(context).hasNotFailed();
            RedisTemplate<?, ?> template = context.getBean("redisTemplate", RedisTemplate.class);
            String pong = template.execute(connection -> connection.ping(), true);
            assertThat(pong).isEqualTo("PONG");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void passwordIsSentAndDataStaysReadableByLegacyTemplate() {
        runner(securedRedis, PASSWORD).run(context -> {
            assertThat(context).hasNotFailed();
            RedisTemplate<String, Object> template = context.getBean("redisTemplate", RedisTemplate.class);
            template.opsForValue().set("rolling-upgrade-key", Map.of("status", "running"));
            template.opsForStream().add("rolling-upgrade-stream", Map.of("output", "line 1"));

            RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(
                    securedRedis.getHost(), securedRedis.getMappedPort(6379));
            standalone.setPassword(RedisPassword.of(PASSWORD));
            JedisConnectionFactory legacyFactory = new JedisConnectionFactory(standalone,
                    JedisClientConfiguration.builder().usePooling().build());
            legacyFactory.afterPropertiesSet();
            legacyFactory.start();
            try {
                RedisTemplate<String, Object> legacy = new RedisTemplate<>();
                legacy.setConnectionFactory(legacyFactory);
                legacy.afterPropertiesSet();

                assertThat(legacy.opsForValue().get("rolling-upgrade-key")).isEqualTo(Map.of("status", "running"));
                List<MapRecord<String, Object, Object>> records = legacy.opsForStream()
                        .read(StreamOffset.fromStart("rolling-upgrade-stream"));
                assertThat(records).hasSize(1);
                assertThat(records.get(0).getValue()).containsEntry("output", "line 1");

                legacy.opsForValue().set("legacy-key", "written by an old pod");
                assertThat(template.opsForValue().get("legacy-key")).isEqualTo("written by an old pod");
            } finally {
                legacyFactory.destroy();
            }
        });
    }

    @Test
    void tlsVerifiesTheServerHostname(@TempDir Path dir) throws Exception {
        char[] password = "changeit".toCharArray();
        Path serverStore = dir.resolve("server.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "redis", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-storetype", "PKCS12",
                "-keystore", serverStore.toString(), "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(keytool.exitValue()).as(new String(keytool.getInputStream().readAllBytes())).isZero();

        KeyStore server = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(serverStore)) {
            server.load(in, password);
        }
        Certificate certificate = server.getCertificate("redis");
        Path certPem = writePem(dir.resolve("cert.pem"), "CERTIFICATE", certificate.getEncoded());
        Path keyPem = writePem(dir.resolve("key.pem"), "PRIVATE KEY", server.getKey("redis", password).getEncoded());
        KeyStore trust = KeyStore.getInstance("JKS");
        trust.load(null, null);
        trust.setCertificateEntry("redis", certificate);
        Path trustStore = dir.resolve("truststore.jks");
        try (OutputStream out = Files.newOutputStream(trustStore)) {
            trust.store(out, password);
        }

        try (GenericContainer<?> tlsRedis = new GenericContainer<>("redis:7-alpine")
                .withCopyFileToContainer(MountableFile.forHostPath(certPem, 0644), "/tls/cert.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(keyPem, 0644), "/tls/key.pem")
                .withCommand("redis-server", "--port", "0", "--tls-port", "6379", "--tls-auth-clients", "no",
                        "--tls-cert-file", "/tls/cert.pem", "--tls-key-file", "/tls/key.pem")
                .withExposedPorts(6379)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))) {
            tlsRedis.start();
            int port = tlsRedis.getMappedPort(6379);

            // The certificate names only "localhost": trusted and matching.
            tlsRunner("localhost", port, trustStore).run(context -> {
                assertThat(context).hasNotFailed();
                RedisTemplate<?, ?> template = context.getBean("redisTemplate", RedisTemplate.class);
                String pong = template.execute(connection -> connection.ping(), true);
                assertThat(pong).isEqualTo("PONG");
            });

            // Same server, same trusted certificate, but reached as 127.0.0.1: the hostname check must refuse it.
            tlsRunner("127.0.0.1", port, trustStore).run(context -> {
                assertThat(context).hasNotFailed();
                RedisTemplate<?, ?> template = context.getBean("redisTemplate", RedisTemplate.class);
                assertThatThrownBy(() -> template.execute(connection -> connection.ping(), true))
                        .hasStackTraceContaining("No subject alternative names matching IP address 127.0.0.1");
            });
        }
    }

    private ApplicationContextRunner tlsRunner(String host, int port, Path trustStore) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, DataRedisAutoConfiguration.class))
                .withUserConfiguration(StreamingConfiguration.class)
                .withPropertyValues(
                        "io.terrakube.api.redis.hostname=" + host,
                        "io.terrakube.api.redis.port=" + port,
                        "io.terrakube.api.redis.ssl=true",
                        "io.terrakube.api.redis.truststorePath=" + trustStore,
                        "io.terrakube.api.redis.truststorePassword=changeit")
                .withInitializer(context -> new RedisEnvironmentPostProcessor(Supplier::get)
                        .postProcessEnvironment(context.getEnvironment(), new SpringApplication()));
    }

    private static Path writePem(Path file, String type, byte[] der) throws Exception {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        Files.writeString(file, "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n",
                StandardCharsets.US_ASCII);
        return file;
    }
}
