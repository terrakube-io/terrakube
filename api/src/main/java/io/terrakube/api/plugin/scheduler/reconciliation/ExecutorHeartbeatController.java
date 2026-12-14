package io.terrakube.api.plugin.scheduler.reconciliation;

import io.terrakube.api.plugin.security.job.ExecutorRequestAccess;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * The heartbeat of an executor that cannot reach Redis: the same key and lifetime the executor's
 * {@code JobExecutionWatchdog} writes itself, read by {@link JobReconciliationSweep} to tell a running job from
 * one whose executor is gone. Executor service token of the job, while it executes; no body.
 */
@Slf4j
@RestController
@RequestMapping("/executor/v1")
public class ExecutorHeartbeatController {

    static final Duration HEARTBEAT_TTL = Duration.ofSeconds(45);

    private final ExecutorRequestAccess executorRequestAccess;
    private final RedisTemplate<String, Object> redisTemplate;

    public ExecutorHeartbeatController(ExecutorRequestAccess executorRequestAccess,
                                       RedisTemplate<String, Object> redisTemplate) {
        this.executorRequestAccess = executorRequestAccess;
        this.redisTemplate = redisTemplate;
    }

    @PutMapping("/organization/{organizationId}/job/{jobId}/heartbeat")
    public ResponseEntity<Void> heartbeat(Authentication authentication, @PathVariable String organizationId,
                                          @PathVariable String jobId) {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.JOB_WRITE, organizationId, null, jobId, null);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        try {
            redisTemplate.opsForValue().set(JobReconciliationSweep.HEARTBEAT_PREFIX + jobId, "1", HEARTBEAT_TTL);
        } catch (RuntimeException e) {
            log.warn("Could not record the heartbeat of job {}: {}", jobId, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5").build();
        }
        return ResponseEntity.noContent().build();
    }
}
