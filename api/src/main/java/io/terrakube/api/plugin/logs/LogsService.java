package io.terrakube.api.plugin.logs;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;
import io.terrakube.api.plugin.state.model.logs.Log;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
@AllArgsConstructor
public class LogsService {

    static final String EXECUTOR_HEARTBEAT_PREFIX = "executor-job-heartbeat:";
    static final Duration EXECUTOR_HEARTBEAT_TTL = Duration.ofSeconds(45);
    private static final int CLUSTER_LUA_BATCH_LIMIT = 1000;
    private static final byte[] CLUSTER_XADD_SCRIPT = ("""
            local maxlen = tonumber(ARGV[1])
            local stride = tonumber(ARGV[2])
            if not stride or stride < 2 then
              return 0
            end
            local count = 0
            local unpackArgs = table.unpack or unpack
            for i = 3, #ARGV, stride do
              if maxlen and maxlen > 0 then
                redis.call('XADD', KEYS[1], 'MAXLEN', '~', maxlen, '*', unpackArgs(ARGV, i, i + stride - 1))
              else
                redis.call('XADD', KEYS[1], '*', unpackArgs(ARGV, i, i + stride - 1))
              end
              count = count + 1
            end
            return count
            """).getBytes(StandardCharsets.UTF_8);

    RedisTemplate redisTemplate;

    LogsProperties properties;

    public void appendLogs(List<Log> logs) {
        if (logs.isEmpty()) {
            return;
        }
        XAddOptions trim = XAddOptions.maxlen(properties.getRedisMaxLen()).approximateTrimming(true);
        if (redisTemplate.getConnectionFactory() instanceof JedisConnectionFactory factory
                && factory.isRedisClusterAware()) {
            // Jedis cluster connections cannot pipeline across slots, so group by jobId key and
            // execute a single-round-trip Lua EVAL per key.
            appendLogsClusterLua(logs);
            return;
        }
        // One pipelined round trip for the whole batch instead of one per line.
        redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            public <K, V> Object execute(RedisOperations<K, V> operations) {
                addAll(operations.opsForStream(), logs, trim);
                return null;
            }
        });
    }

    @SuppressWarnings("unchecked")
    void appendLogsClusterLua(List<Log> logs) {
        Map<String, List<Log>> byJob = new LinkedHashMap<>();
        for (Log entry : logs) {
            entry.setOutput(LogLine.cap(entry.getOutput(), properties.getAppendLineMaxBytes()));
            byJob.computeIfAbsent(String.valueOf(entry.getJobId()), ignored -> new java.util.ArrayList<>()).add(entry);
        }

        RedisSerializer<Object> fallback = RedisSerializer.java();
        RedisSerializer keySerializer = redisTemplate.getKeySerializer() != null
                ? redisTemplate.getKeySerializer()
                : fallback;
        RedisSerializer hashKeySerializer = redisTemplate.getHashKeySerializer() != null
                ? redisTemplate.getHashKeySerializer()
                : fallback;
        RedisSerializer hashValueSerializer = redisTemplate.getHashValueSerializer() != null
                ? redisTemplate.getHashValueSerializer()
                : fallback;
        byte[] maxLenArg = String.valueOf(properties.getRedisMaxLen()).getBytes(StandardCharsets.UTF_8);

        for (Map.Entry<String, List<Log>> jobGroup : byJob.entrySet()) {
            byte[] serializedKey = serialize(keySerializer, jobGroup.getKey());
            List<Log> groupLogs = jobGroup.getValue();
            for (int start = 0; start < groupLogs.size(); start += CLUSTER_LUA_BATCH_LIMIT) {
                int end = Math.min(start + CLUSTER_LUA_BATCH_LIMIT, groupLogs.size());
                List<Log> chunk = groupLogs.subList(start, end);
                int stride = chunk.get(0).toStrMap().size() * 2;
                byte[] strideArg = String.valueOf(stride).getBytes(StandardCharsets.UTF_8);
                List<byte[]> argsList = new ArrayList<>(3 + chunk.size() * stride);
                argsList.add(serializedKey);
                argsList.add(maxLenArg);
                argsList.add(strideArg);
                for (Log entry : chunk) {
                    Map<String, String> fields = entry.toStrMap();
                    if (fields.size() * 2 != stride) {
                        throw new IllegalStateException("Inconsistent log entry field count in cluster batch");
                    }
                    for (Map.Entry<String, String> field : fields.entrySet()) {
                        argsList.add(serialize(hashKeySerializer, field.getKey()));
                        argsList.add(serialize(hashValueSerializer, field.getValue()));
                    }
                }
                byte[][] keysAndArgs = argsList.toArray(new byte[0][]);
                redisTemplate.execute((RedisCallback<Long>) connection ->
                        connection.scriptingCommands().eval(CLUSTER_XADD_SCRIPT, ReturnType.INTEGER, 1, keysAndArgs));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static byte[] serialize(RedisSerializer serializer, Object value) {
        if (value == null) {
            return new byte[0];
        }
        byte[] bytes = serializer.serialize(value);
        return bytes != null ? bytes : new byte[0];
    }

    /**
     * Publishes a live structured output update to the {@code <jobId>-context} Redis stream.
     */
    @SuppressWarnings("unchecked")
    public void publishContextUpdate(int jobId, String stepId, String structuredJson) {
        Map<String, String> streamData = new LinkedHashMap<>();
        streamData.put("jobId", String.valueOf(jobId));
        if (stepId != null) {
            streamData.put("stepId", stepId);
        }
        streamData.put("output", structuredJson);
        XAddOptions trim = XAddOptions.maxlen(properties.getRedisMaxLen()).approximateTrimming(true);
        redisTemplate.opsForStream().add(jobId + "-context", streamData, trim);
    }

    @SuppressWarnings("unchecked")
    private void addAll(StreamOperations streamOps, List<Log> logs, XAddOptions trim) {
        for (Log log : logs) {
            log.setOutput(LogLine.cap(log.getOutput(), properties.getAppendLineMaxBytes()));
            streamOps.add(log.getJobId().toString(), log.toStrMap(), trim);
        }
    }

    public void setupConsumerGroups(String jobId) {
        try {
            redisTemplate.opsForStream().createGroup(jobId, "CLI");
        } catch (Exception ex) {
            log.error(ex.getMessage());
        }
        try {
            redisTemplate.opsForStream().createGroup(jobId, "UI");
        } catch (Exception ex) {
            log.error(ex.getMessage());
        }
    }

    /** Refreshes the Redis heartbeat key so {@code JobReconciliationSweep} knows an API-only executor is alive. */
    public void refreshExecutorHeartbeat(int jobId) {
        try {
            if (redisTemplate != null && redisTemplate.opsForValue() != null) {
                redisTemplate.opsForValue().set(EXECUTOR_HEARTBEAT_PREFIX + jobId, "1", EXECUTOR_HEARTBEAT_TTL);
            }
        } catch (DataAccessException e) {
            log.warn("Could not refresh executor heartbeat for Job {}: {}", jobId, e.getMessage());
        }
    }

    /** Deletes the Redis heartbeat key when a job finishes on an API-only executor. */
    public void deleteExecutorHeartbeat(int jobId) {
        try {
            if (redisTemplate != null) {
                redisTemplate.delete(EXECUTOR_HEARTBEAT_PREFIX + jobId);
            }
        } catch (DataAccessException e) {
            log.warn("Could not delete executor heartbeat for Job {}: {}", jobId, e.getMessage());
        }
    }
}
