package io.terrakube.api.plugin.scheduler;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One worker's hold on a job's Redis execution lock. The value stored under the key is a token
 * unique to this hold, so every later operation is checked against it in Redis: a worker whose
 * lock expired can neither extend, release nor dispatch under the lock a successor now holds.
 *
 * <p>Every Redis failure is read as "ownership not confirmed" (fail closed).
 */
@Slf4j
public class ExecutionLease {
    // Hash-tagging by {jobId} co-locates the execution lock and dispatch claim keys in the same
    // Redis Cluster slot so claimScript's two-key Lua script never fails with CROSSSLOT. Under
    // JdkSerializationRedisSerializer, keys must stay under 123 bytes so the 2-byte length prefix
    // never contains 0x7b ('{').
    static final String LOCK_PREFIX = "job-execution-lock:";
    static final String CLAIM_PREFIX = "job-dispatch-claim:";

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    // Deletes a claim only while it is still this token's.
    private static final DefaultRedisScript<Long> UNCLAIM_SCRIPT = RELEASE_SCRIPT;

    // The TTLs are written into the script as number literals rather than passed as arguments:
    // arguments go through the template's value serializer (JDK serialization here), which turns a
    // number into bytes Redis cannot read as an integer. Only the token, which was stored through
    // the same serializer, is passed in.
    private static final Map<String, DefaultRedisScript<Long>> TTL_SCRIPTS = new ConcurrentHashMap<>();

    private static DefaultRedisScript<Long> renewScript(Duration ttl) {
        return TTL_SCRIPTS.computeIfAbsent("renew:" + ttl.toMillis(), key -> new DefaultRedisScript<>(
                "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], "
                        + ttl.toMillis() + ") else return 0 end", Long.class));
    }

    // KEYS[1] = execution lock, KEYS[2] = dispatch claim. The claim is only written while this
    // token still owns the lock, and only if nobody has claimed this step before, in one step.
    private static DefaultRedisScript<Long> claimScript(Duration ttl) {
        return TTL_SCRIPTS.computeIfAbsent("claim:" + ttl.toMillis(), key -> new DefaultRedisScript<>(
                "if redis.call('get', KEYS[1]) ~= ARGV[1] then return 0 end "
                        + "if redis.call('set', KEYS[2], ARGV[1], 'NX', 'PX', " + ttl.toMillis()
                        + ") then return 1 else return 0 end", Long.class));
    }

    private final RedisTemplate<String, Object> redisTemplate;
    private final String jobId;
    private final String token;
    private final Duration lockTtl;
    private final Duration claimTtl;
    private final AtomicBoolean lost = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private ExecutionLease(RedisTemplate<String, Object> redisTemplate, String jobId, Duration lockTtl, Duration claimTtl) {
        this.redisTemplate = redisTemplate;
        this.jobId = jobId;
        this.token = UUID.randomUUID().toString();
        this.lockTtl = lockTtl;
        this.claimTtl = claimTtl;
    }

    /** Returns the lease when this worker got the lock; empty when it is held elsewhere or Redis is unreachable. */
    public static Optional<ExecutionLease> acquire(RedisTemplate<String, Object> redisTemplate, int jobId,
            Duration lockTtl, Duration claimTtl) {
        return acquire(redisTemplate, Integer.toString(jobId), lockTtl, claimTtl);
    }

    /** A separate namespace keeps the short sweep lease independent of numeric Terraform job ids. */
    public static Optional<ExecutionLease> acquireVcsSweep(RedisTemplate<String, Object> redisTemplate) {
        return acquire(redisTemplate, "vcs-oauth-sweep", Duration.ofSeconds(90), Duration.ZERO);
    }

    private static Optional<ExecutionLease> acquire(RedisTemplate<String, Object> redisTemplate, String jobId,
            Duration lockTtl, Duration claimTtl) {
        ExecutionLease lease = new ExecutionLease(redisTemplate, jobId, lockTtl, claimTtl);
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey(jobId), lease.token, lockTtl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(lease) : Optional.empty();
        } catch (DataAccessException e) {
            log.warn("Could not reach Redis to acquire execution lock for Job {}, will retry: {}", jobId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Extends the lock if this worker still owns it. Marks the lease lost when it does not, unless
     * the worker released it itself: a renewal already running when the work finished can reach
     * Redis after {@link #release()} deleted the key, and that is a normal end, not a lost lock.
     */
    public boolean renew() {
        if (lost.get() || released.get()) {
            return false;
        }
        boolean owned = runScript(renewScript(lockTtl), List.of(lockKey(jobId)), token);
        if (!owned && !released.get()) {
            lost.set(true);
            log.error("Job {} lost its execution lock before this worker finished; it will not dispatch", jobId);
        }
        return owned;
    }

    public boolean isLost() {
        return lost.get();
    }

    /**
     * Claims the right to submit this step to an executor. True only if this worker still owns the
     * lock and no other attempt has claimed the step. The claim outlives the lock on purpose, so a
     * second worker cannot submit the same step after this one's lock expires.
     */
    public boolean claimDispatch(String stepId) {
        if (lost.get()) {
            return false;
        }
        boolean claimed = runScript(claimScript(claimTtl), List.of(lockKey(jobId), claimKey(stepId)), token);
        if (!claimed) {
            log.warn("Job {} Step {} was not claimed for dispatch: the lock is lost or the step was already claimed", jobId, stepId);
        }
        return claimed;
    }

    /** For a submission that definitely did not reach an executor, so the step may be dispatched again. */
    public void releaseDispatchClaim(String stepId) {
        runScript(UNCLAIM_SCRIPT, List.of(claimKey(stepId)), token);
    }

    public void release() {
        released.set(true);
        runScript(RELEASE_SCRIPT, List.of(lockKey(jobId)), token);
    }

    static String lockKey(int jobId) {
        return lockKey(Integer.toString(jobId));
    }

    private static String lockKey(String jobId) {
        return LOCK_PREFIX + "{" + jobId + "}";
    }

    static String claimKey(int jobId, String stepId) {
        return claimKey(Integer.toString(jobId), stepId);
    }

    private static String claimKey(String jobId, String stepId) {
        return CLAIM_PREFIX + "{" + jobId + "}:" + stepId;
    }

    private String claimKey(String stepId) {
        return claimKey(jobId, stepId);
    }

    private boolean runScript(DefaultRedisScript<Long> script, List<String> keys, Object... args) {
        try {
            Long result = redisTemplate.execute(script, keys, args);
            return result != null && result > 0;
        } catch (DataAccessException e) {
            // The lock's TTL self-heals a failed release; for renew and claim this is "not owned".
            log.warn("Could not reach Redis for the execution lock of Job {}: {}", jobId, e.getMessage());
            return false;
        }
    }
}
