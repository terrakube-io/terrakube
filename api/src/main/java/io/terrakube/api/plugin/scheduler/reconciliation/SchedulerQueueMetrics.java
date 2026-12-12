package io.terrakube.api.plugin.scheduler.reconciliation;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Queue-liveness gauges for the shared executor pool. Alert when the head age rises while
 * {@code quartz.jobs.executing} is ~0 - idle executors with a blocked queue (design doc §3.9).
 *
 * <p>With per-target FIFO the global head is only the oldest of the queue heads, so one executor
 * that is down pins it while every other queue drains. {@code
 * terrakube.scheduler.executor.target.queue.head.age.seconds}, tagged with the executor target
 * ({@code agent:<id>}, {@code org:<id>} or {@code default}), shows the head age of each queue.
 */
@Component
@Slf4j
public class SchedulerQueueMetrics {

    static final String TARGET_HEAD_AGE = "terrakube.scheduler.executor.target.queue.head.age.seconds";

    private final JobRepository jobRepository;
    private final MeterRegistry meterRegistry;
    private final DispatchRetryProperties dispatchRetryProperties;
    private final ReconciliationProperties reconciliationProperties;
    private MultiGauge targetHeadAge;

    public SchedulerQueueMetrics(JobRepository jobRepository, MeterRegistry meterRegistry,
            DispatchRetryProperties dispatchRetryProperties, ReconciliationProperties reconciliationProperties) {
        this.jobRepository = jobRepository;
        this.meterRegistry = meterRegistry;
        this.dispatchRetryProperties = dispatchRetryProperties;
        this.reconciliationProperties = reconciliationProperties;
    }

    @PostConstruct
    public void registerGauges() {
        Gauge.builder("terrakube.scheduler.executor.queue.depth", jobRepository,
                        JobRepository::countDispatchEligibleJobs)
                .description("Jobs currently eligible for the shared executor pool (guarded FIFO query)")
                .register(meterRegistry);
        Gauge.builder("terrakube.scheduler.executor.queue.head.job", this, SchedulerQueueMetrics::headJobId)
                .description("Numeric id of the eligible FIFO head job, -1 if the queue is empty")
                .register(meterRegistry);
        Gauge.builder("terrakube.scheduler.executor.queue.head.age.seconds", this,
                        SchedulerQueueMetrics::headAgeSeconds)
                .description("Age in seconds of the eligible FIFO head job, 0 if the queue is empty")
                .register(meterRegistry);
        Gauge.builder("terrakube.scheduler.executor.queue.dispatch.deferred", this,
                        SchedulerQueueMetrics::dispatchDeferredCount)
                .description("Pending/approved jobs currently excluded from dispatch purely by dispatch-retry backoff")
                .register(meterRegistry);
        Gauge.builder("terrakube.scheduler.executor.queue.locked.skipped", jobRepository,
                        JobRepository::countJobsHeldByLockedWorkspace)
                .description("Pending/approved jobs excluded from the FIFO queue because their workspace is locked")
                .register(meterRegistry);
        targetHeadAge = MultiGauge.builder(TARGET_HEAD_AGE)
                .description("Age in seconds of the head job of each executor target's FIFO queue (per-target FIFO only)")
                .register(meterRegistry);
    }

    // A tagged row per queue cannot be computed lazily like the gauges above (the set of targets
    // changes), so it is refreshed on the same 30s rhythm as the jobs' own retries.
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void refreshTargetHeadAges() {
        if (targetHeadAge == null) {
            return;
        }
        if (!reconciliationProperties.isPerTargetFifoEnabled()) {
            targetHeadAge.register(List.of(), true);
            return;
        }
        try {
            targetHeadAge.register(targetHeadAgeRows(), true);
        } catch (RuntimeException e) {
            log.warn("Could not refresh the per-target queue head ages: {}", e.getMessage());
        }
    }

    private List<MultiGauge.Row<?>> targetHeadAgeRows() {
        // Heads come oldest first, so the first one seen per target is the head of its queue.
        Map<String, Integer> headPerTarget = new LinkedHashMap<>();
        for (JobRepository.QueueHead head : jobRepository.findPerTargetQueueHeads(true, useNotDeferredQuery())) {
            headPerTarget.putIfAbsent(head.target(), head.jobId());
        }
        if (headPerTarget.isEmpty()) {
            return List.of();
        }
        // Only the dates: loading the jobs would pull their whole eager graph on every refresh.
        Map<Integer, Date> created = new HashMap<>();
        for (Object[] row : jobRepository.findCreatedDateRows(List.copyOf(headPerTarget.values()))) {
            if (row[1] != null) {
                created.put(((Number) row[0]).intValue(), (Date) row[1]);
            }
        }
        long now = System.currentTimeMillis();
        return headPerTarget.entrySet().stream()
                .filter(entry -> created.containsKey(entry.getValue()))
                .<MultiGauge.Row<?>>map(entry -> MultiGauge.Row.of(Tags.of("target", entry.getKey()),
                        Math.max(0, (now - created.get(entry.getValue()).getTime()) / 1000.0)))
                .toList();
    }

    // These gauges already always use the guarded (step-aware) query regardless of
    // ReconciliationProperties.admissionGuardEnabled - a pre-existing, deliberate simplification
    // for an observability-only read. Passing admissionGuardEnabled=true here keeps that same
    // simplification while reusing the one shared "is deferral active" computation, so once
    // admissionDeferralEnabled is on, a job merely parked in backoff doesn't read here as a
    // stuck-queue-head false alarm.
    private boolean useNotDeferredQuery() {
        return dispatchRetryProperties.isAdmissionDeferralActive(true);
    }

    static double headJobId(SchedulerQueueMetrics self) {
        Integer id = self.useNotDeferredQuery()
                ? self.jobRepository.findNextDispatchableExecutableNotDeferredJobId()
                : self.jobRepository.findNextDispatchableExecutableJobId();
        return id == null ? -1 : id;
    }

    static double headAgeSeconds(SchedulerQueueMetrics self) {
        Integer id = self.useNotDeferredQuery()
                ? self.jobRepository.findNextDispatchableExecutableNotDeferredJobId()
                : self.jobRepository.findNextDispatchableExecutableJobId();
        if (id == null) {
            return 0;
        }
        return self.jobRepository.findById(id)
                .map(Job::getCreatedDate)
                .map(created -> Math.max(0, (System.currentTimeMillis() - created.getTime()) / 1000.0))
                .orElse(0.0);
    }

    static double dispatchDeferredCount(SchedulerQueueMetrics self) {
        return Math.max(0, self.jobRepository.countDispatchEligibleJobs()
                - self.jobRepository.countDispatchEligibleNotDeferredJobs());
    }
}
