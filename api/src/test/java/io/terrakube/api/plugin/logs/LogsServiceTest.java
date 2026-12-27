package io.terrakube.api.plugin.logs;

import io.terrakube.api.plugin.state.model.logs.Log;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StreamOperations;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LogsServiceTest {

    @Mock
    RedisTemplate<String, Object> redisTemplate;

    @Mock
    StreamOperations<String, Object, Object> streamOps;

    private Log logEntry(int jobId) {
        Log log = new Log();
        log.setJobId(jobId);
        log.setStepId("step-1");
        log.setLineNumber(1);
        log.setOutput("line");
        return log;
    }

    private LogsService service() {
        LogsProperties props = new LogsProperties();
        props.setRedisMaxLen(200_000);
        return new LogsService(redisTemplate, props);
    }

    @Test
    void appendLogsTrimsEachStreamApproximatelyInOnePipeline() {
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        when(redisTemplate.executePipelined(any(SessionCallback.class)))
                .thenAnswer(inv -> {
                    inv.<SessionCallback<?>>getArgument(0).execute(redisTemplate);
                    return List.of();
                });

        service().appendLogs(List.of(logEntry(1), logEntry(1), logEntry(2)));

        verify(redisTemplate, times(1)).executePipelined(any(SessionCallback.class));
        ArgumentCaptor<XAddOptions> opts = ArgumentCaptor.forClass(XAddOptions.class);
        verify(streamOps, times(3)).add(any(String.class), any(Map.class), opts.capture());
        assertEquals(200_000L, opts.getValue().getMaxlen());
        assertTrue(opts.getValue().isApproximateTrimming());
        verify(streamOps, times(2)).add(eq("1"), any(Map.class), any(XAddOptions.class));
        verify(streamOps, times(1)).add(eq("2"), any(Map.class), any(XAddOptions.class));
    }

    @Test
    void appendLogsInClusterModeExecutesLuaPerJobWithoutPipeline() {
        JedisConnectionFactory clusterFactory = mock(JedisConnectionFactory.class);
        when(clusterFactory.isRedisClusterAware()).thenReturn(true);
        when(redisTemplate.getConnectionFactory()).thenReturn(clusterFactory);
        org.springframework.data.redis.connection.RedisConnection conn =
                mock(org.springframework.data.redis.connection.RedisConnection.class);
        org.springframework.data.redis.connection.RedisScriptingCommands scripting =
                mock(org.springframework.data.redis.connection.RedisScriptingCommands.class);
        when(conn.scriptingCommands()).thenReturn(scripting);
        when(redisTemplate.execute(any(RedisCallback.class)))
                .thenAnswer(inv -> inv.<RedisCallback<Long>>getArgument(0).doInRedis(conn));

        service().appendLogs(List.of(logEntry(1), logEntry(1), logEntry(2)));

        verify(redisTemplate, never()).executePipelined(any(SessionCallback.class));
        verify(redisTemplate, times(2)).execute(any(RedisCallback.class));
        verify(streamOps, never()).add(any(String.class), any(Map.class), any(XAddOptions.class));

        ArgumentCaptor<byte[]> scriptCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<byte[][]> argsCaptor = ArgumentCaptor.forClass(byte[][].class);
        verify(scripting, times(2)).eval(scriptCaptor.capture(),
                eq(org.springframework.data.redis.connection.ReturnType.INTEGER), eq(1), argsCaptor.capture());
        String lua = new String(scriptCaptor.getValue(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(lua.contains("if maxlen and maxlen > 0 then"));
        byte[][] firstJobArgs = argsCaptor.getAllValues().get(0);
        // 3 header slots (key, maxlen, stride) + 2 entries * (4 fields * 2) = 19 elements
        assertEquals(3 + 2 * 8, firstJobArgs.length);
        assertEquals("200000", new String(firstJobArgs[1], java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("8", new String(firstJobArgs[2], java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void refreshAndDeleteExecutorHeartbeatWriteAndDeleteKeyWithTtl() {
        org.springframework.data.redis.core.ValueOperations<String, Object> valueOps =
                mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        service().refreshExecutorHeartbeat(42);
        verify(valueOps).set("executor-job-heartbeat:42", "1", LogsService.EXECUTOR_HEARTBEAT_TTL);

        service().deleteExecutorHeartbeat(42);
        verify(redisTemplate).delete("executor-job-heartbeat:42");
    }

    @Test
    void publishContextUpdateWritesToContextStreamWithApproximateTrim() {
        when(redisTemplate.opsForStream()).thenReturn(streamOps);

        service().publishContextUpdate(42, "step-1", "{\"phase\":\"plan\"}");

        ArgumentCaptor<Map<String, String>> written = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<XAddOptions> opts = ArgumentCaptor.forClass(XAddOptions.class);
        verify(streamOps).add(eq("42-context"), written.capture(), opts.capture());
        assertEquals("42", written.getValue().get("jobId"));
        assertEquals("step-1", written.getValue().get("stepId"));
        assertEquals("{\"phase\":\"plan\"}", written.getValue().get("output"));
        assertEquals(200_000L, opts.getValue().getMaxlen());
        assertTrue(opts.getValue().isApproximateTrimming());
    }

    @Test
    void aLineLongerThanTheLimitIsCutBeforeItIsWrittenToTheStream() {
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        when(redisTemplate.executePipelined(any(SessionCallback.class)))
                .thenAnswer(inv -> {
                    inv.<SessionCallback<?>>getArgument(0).execute(redisTemplate);
                    return List.of();
                });
        LogsProperties props = new LogsProperties();
        props.setAppendLineMaxBytes(100);
        Log entry = logEntry(42);
        entry.setOutput("q".repeat(150));

        new LogsService(redisTemplate, props).appendLogs(List.of(entry));

        ArgumentCaptor<Map<String, String>> written = ArgumentCaptor.forClass(Map.class);
        verify(streamOps).add(eq("42"), written.capture(), any(XAddOptions.class));
        assertTrue(written.getValue().get("output").startsWith("q".repeat(100) + " ... [50 bytes left out"));
    }
}
