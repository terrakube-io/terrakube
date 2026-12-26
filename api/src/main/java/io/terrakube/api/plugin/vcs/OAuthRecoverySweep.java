package io.terrakube.api.plugin.vcs;

import io.terrakube.api.plugin.scheduler.ExecutionLease;
import io.terrakube.api.repository.VcsRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "io.terrakube.vcs.recovery.enabled", matchIfMissing = true)
public class OAuthRecoverySweep {
    private final RedisTemplate<String, Object> redis;
    private final VcsRepository repository;
    private final OAuthRecovery recovery;
    private final Semaphore capacity = new Semaphore(32);
    private final ExecutorService workers = Executors.newFixedThreadPool(4,
            Thread.ofPlatform().daemon().name("oauth-refresh-", 0).factory());

    // First run at startup. Lease only the short query and enqueue phase. Each worker must still
    // claim its connection in the database because Quartz and requests can race this scan.
    @Scheduled(fixedDelay = 15_000, initialDelay = 0)
    public void scan() {
        int available = capacity.availablePermits();
        if (available == 0) return;
        ExecutionLease.acquireVcsSweep(redis).ifPresent(lease -> {
            try {
                Instant now = Instant.now();
                var ids = repository.dueForRefresh(Date.from(now), Date.from(now.plus(OAuthRecovery.WINDOW)),
                        PageRequest.of(0, available));
                for (UUID id : ids) {
                    capacity.acquireUninterruptibly();
                    workers.execute(() -> {
                        try {
                            recovery.refresh(id, "sweep");
                        } catch (RuntimeException e) {
                            log.warn("VCS recovery failed for {} ({})", id, e.getClass().getSimpleName());
                        } finally {
                            capacity.release();
                        }
                    });
                }
            } finally {
                lease.release();
            }
        });
    }

    @PreDestroy
    void stop() {
        workers.shutdown();
    }
}
