package io.terrakube.api.plugin.vcs;

import io.terrakube.api.plugin.scheduler.ExecutionLease;
import io.terrakube.api.repository.VcsRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "io.terrakube.vcs.recovery.enabled", matchIfMissing = true)
public class OAuthRecoverySweep {
    private final RedisTemplate<String, Object> redis;
    private final VcsRepository repository;
    private final OAuthRecovery recovery;
    private static final int MAX_OUTSTANDING = 32;
    private final Semaphore capacity = new Semaphore(MAX_OUTSTANDING);
    private final Set<UUID> outstanding = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;
    private final ExecutorService workers = Executors.newFixedThreadPool(4,
            Thread.ofPlatform().daemon().name("oauth-refresh-", 0).factory());

    // Quartz calls this singleton on the elected pod. Lease only the short query and enqueue phase. Each worker must still
    // claim its connection in the database because earlier workers and per-connection jobs can overlap.
    public boolean scan() {
        int available = capacity.availablePermits();
        if (stopping || available == 0) return false;
        return ExecutionLease.acquireVcsSweep(redis).map(lease -> {
            try {
                Instant now = Instant.now();
                var ids = repository.dueForRefresh(Date.from(now), Date.from(now.plus(OAuthRecovery.WINDOW)),
                        PageRequest.of(0, MAX_OUTSTANDING));
                // Query the whole window so queued IDs do not hide new work behind them.
                for (UUID id : ids) {
                    if (stopping) return false;
                    if (!outstanding.add(id)) continue;
                    if (!capacity.tryAcquire()) {
                        outstanding.remove(id);
                        break;
                    }
                    try {
                        workers.execute(() -> runRefresh(id));
                    } catch (RejectedExecutionException rejected) {
                        release(id);
                        return false;
                    }
                }
                return !stopping;
            } finally {
                lease.release();
            }
        }).orElse(false);
    }

    private void runRefresh(UUID id) {
        try {
            if (!stopping) recovery.refresh(id, "sweep");
        } catch (RuntimeException e) {
            log.warn("VCS recovery failed for {} ({})", id, e.getClass().getSimpleName());
        } finally {
            release(id);
        }
    }

    private void release(UUID id) {
        outstanding.remove(id);
        capacity.release();
    }

    @PreDestroy
    void stop() {
        stopping = true;
        workers.shutdown();
        try {
            // Leave room for the rest of the API to close during pod termination.
            if (!workers.awaitTermination(25, TimeUnit.SECONDS)) {
                log.warn("VCS OAuth workers still active at shutdown deadline");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while draining VCS OAuth workers");
        }
    }
}
