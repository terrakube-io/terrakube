package io.terrakube.api.plugin.scheduler;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Cluster-wide bookkeeping in Redis for {@link ScheduleJobService#wakeQueueHead}, shared by every
 * API replica (each one hears the executor doorbell). Pure optimisation: every job keeps its own
 * 30s trigger and takes the {@link ExecutionLease} before it dispatches, so when Redis cannot be
 * read these answer "go ahead" and the API wakes queue heads as it would without them.
 *
 * <ul>
 *   <li>A pending wake: a one-shot wake of a queue head that is scheduled but has not run yet.
 *       Waking that head again before it runs adds nothing, since the run reads the queue as it is
 *       when it starts, so one doorbell heard by every replica, or a burst of dispatches, schedules
 *       one wake per head instead of one per replica or per dispatch.</li>
 *   <li>An unreachable executor target: the last dispatch to it got no answer (connection or DNS
 *       failure, gateway error, timeout). Such an executor does not ring the doorbell, so its queue
 *       head is left to its own 30s trigger instead of redoing its dispatch preparation (VCS token,
 *       variables, dynamic credentials) every time another executor makes progress. An executor
 *       that answered 503 is only full and stays wakeable: it rings the doorbell when a slot frees.</li>
 * </ul>
 */
@Component
@Slf4j
public class QueueWakeSignals {

    static final String PENDING_WAKE_PREFIX = "queue-head-wake:";
    static final String UNREACHABLE_PREFIX = "executor-target-unreachable:";
    // Longer than a wake normally waits for a Quartz thread; only matters if the wake is lost.
    static final Duration PENDING_WAKE_TTL = Duration.ofSeconds(60);
    // One recurring tick: by then the head has tried the executor again on its own.
    static final Duration UNREACHABLE_TTL = Duration.ofSeconds(ScheduleJobService.JOB_CONTEXT_INTERVAL);

    private final RedisTemplate<String, Object> redisTemplate;

    public QueueWakeSignals(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /** True when no wake of this job is pending yet, and records one; true too when Redis fails. */
    public boolean claimWake(int jobId) {
        try {
            Boolean claimed = redisTemplate.opsForValue().setIfAbsent(PENDING_WAKE_PREFIX + jobId, "1", PENDING_WAKE_TTL);
            return !Boolean.FALSE.equals(claimed);
        } catch (RuntimeException e) {
            log.debug("Could not record the wake of job {}, waking it anyway: {}", jobId, e.getMessage());
            return true;
        }
    }

    /** The pending wake of this job has started (or could not be scheduled): wake it again on the next signal. */
    public void releaseWake(int jobId) {
        try {
            redisTemplate.delete(PENDING_WAKE_PREFIX + jobId);
        } catch (RuntimeException e) {
            log.debug("Could not clear the wake of job {}, it expires on its own: {}", jobId, e.getMessage());
        }
    }

    public void markUnreachable(String target) {
        try {
            redisTemplate.opsForValue().set(UNREACHABLE_PREFIX + target, "1", UNREACHABLE_TTL);
        } catch (RuntimeException e) {
            log.debug("Could not record executor target {} as unreachable: {}", target, e.getMessage());
        }
    }

    public void markReachable(String target) {
        try {
            redisTemplate.delete(UNREACHABLE_PREFIX + target);
        } catch (RuntimeException e) {
            log.debug("Could not clear executor target {} as unreachable: {}", target, e.getMessage());
        }
    }

    /** Which of these targets did not answer their last dispatch; none when Redis fails. */
    public Set<String> unreachable(Collection<String> targets) {
        if (targets.isEmpty()) {
            return Set.of();
        }
        List<String> ordered = List.copyOf(new LinkedHashSet<>(targets));
        try {
            List<Object> values = redisTemplate.opsForValue().multiGet(ordered.stream().map(t -> UNREACHABLE_PREFIX + t).toList());
            if (values == null) {
                return Set.of();
            }
            Set<String> unreachable = new HashSet<>();
            for (int i = 0; i < ordered.size() && i < values.size(); i++) {
                if (values.get(i) != null) {
                    unreachable.add(ordered.get(i));
                }
            }
            return unreachable;
        } catch (RuntimeException e) {
            log.debug("Could not read unreachable executor targets, waking every queue head: {}", e.getMessage());
            return Set.of();
        }
    }
}
