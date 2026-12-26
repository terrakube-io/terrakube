package io.terrakube.api.plugin.logs;

import io.terrakube.api.plugin.state.model.logs.Log;
import io.terrakube.api.plugin.streaming.RedisStreamReader;
import io.terrakube.api.plugin.streaming.StreamingConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisClientConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executes {@link LogsService#appendLogsClusterLua(List)} against a real Redis 7 instance with the
 * production {@code redisTemplate} serializers and verifies {@link RedisStreamReader} reads entries back.
 */
@Testcontainers
class LogsServiceClusterLuaRedisIntegrationTest {

    @Container
    private static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static JedisConnectionFactory connectionFactory;
    private static RedisTemplate<String, Object> redisTemplate;

    @BeforeAll
    static void connect() {
        connectionFactory = new JedisConnectionFactory(
                new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)),
                JedisClientConfiguration.builder().usePooling().build());
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StreamingConfiguration().redisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @Test
    void clusterLuaScriptAppendsAndRedisStreamReaderDeserializesWithMaxLenPositiveAndEmptyValues() {
        LogsProperties props = new LogsProperties();
        props.setRedisMaxLen(100);
        LogsService logsService = new LogsService(redisTemplate, props);

        Log normal = logEntry(7001, "step-1", 1, "Terraform initialized");
        Log emptyFields = logEntry(7001, "", 2, "");
        Log secondJob = logEntry(7002, "step-2", 5, "Apply complete!");

        logsService.appendLogsClusterLua(List.of(normal, emptyFields, secondJob));

        RedisStreamReader reader = new RedisStreamReader(redisTemplate);
        @SuppressWarnings("unchecked")
        List<MapRecord<Object, Object, Object>> job7001Records =
                (List<MapRecord<Object, Object, Object>>) (List<?>) reader.readAfterPage("7001", RecordId.of("0-0"), 10);
        assertThat(job7001Records).hasSize(2);

        Map<Object, Object> firstMap = job7001Records.get(0).getValue();
        assertThat(firstMap.get("jobId")).isEqualTo("7001");
        assertThat(firstMap.get("stepId")).isEqualTo("step-1");
        assertThat(firstMap.get("lineNumber")).isEqualTo("1");
        assertThat(firstMap.get("output")).isEqualTo("Terraform initialized");

        Map<Object, Object> emptyMap = job7001Records.get(1).getValue();
        assertThat(emptyMap.get("jobId")).isEqualTo("7001");
        assertThat(emptyMap.get("stepId")).isEqualTo("");
        assertThat(emptyMap.get("lineNumber")).isEqualTo("2");
        assertThat(emptyMap.get("output")).isEqualTo("");

        @SuppressWarnings("unchecked")
        List<MapRecord<Object, Object, Object>> job7002Records =
                (List<MapRecord<Object, Object, Object>>) (List<?>) reader.readAfterPage("7002", RecordId.of("0-0"), 10);
        assertThat(job7002Records).hasSize(1);
        assertThat(job7002Records.get(0).getValue().get("output")).isEqualTo("Apply complete!");
    }

    @Test
    void clusterLuaScriptAppendsWithoutTrimWhenMaxLenIsZero() {
        LogsProperties props = new LogsProperties();
        props.setRedisMaxLen(0);
        LogsService logsService = new LogsService(redisTemplate, props);

        logsService.appendLogsClusterLua(List.of(
                logEntry(7003, "step-a", 1, "line-1"),
                logEntry(7003, "", 2, "")));

        RedisStreamReader reader = new RedisStreamReader(redisTemplate);
        @SuppressWarnings("unchecked")
        List<MapRecord<Object, Object, Object>> records =
                (List<MapRecord<Object, Object, Object>>) (List<?>) reader.readAfterPage("7003", RecordId.of("0-0"), 10);
        assertThat(records).hasSize(2);
        assertThat(records.get(0).getValue().get("output")).isEqualTo("line-1");
        assertThat(records.get(1).getValue().get("stepId")).isEqualTo("");
        assertThat(records.get(1).getValue().get("output")).isEqualTo("");
    }

    private static Log logEntry(int jobId, String stepId, int lineNumber, String output) {
        Log entry = new Log();
        entry.setJobId(jobId);
        entry.setStepId(stepId);
        entry.setLineNumber(lineNumber);
        entry.setOutput(output);
        return entry;
    }
}
