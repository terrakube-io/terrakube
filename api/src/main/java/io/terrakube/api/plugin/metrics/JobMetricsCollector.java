package io.terrakube.api.plugin.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.JobStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@Component
@Slf4j
public class JobMetricsCollector {
    private record Snapshot(Map<JobStatus, Long> counts, long oldestApproval, long collectedAt) {}

    private final JobRepository jobs;
    private final TransactionTemplate read;
    private final MultiGauge details;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(new Snapshot(Map.of(), 0, 0));

    public JobMetricsCollector(JobRepository jobs, MeterRegistry registry, PlatformTransactionManager transactions,
            @Value("${io.terrakube.metrics.jobs.detailed-enabled:${JobMetricsDetailedEnabled:true}}") boolean enabled) {
        this.jobs = jobs;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        for (JobStatus status : JobStatus.values()) {
            Gauge.builder("terrakube.admin.jobs", this, self -> self.snapshot.get().counts.getOrDefault(status, 0L))
                    .tag("status", status.name()).description("Retained jobs in active workspaces").register(registry);
        }
        Gauge.builder("terrakube.admin.oldest.approval.age.seconds", this, JobMetricsCollector::approvalAge)
                .description("Seconds since the oldest last update of a run waiting for approval").register(registry);
        Gauge.builder("terrakube.admin.metrics.last.success.timestamp.seconds", this, self -> self.snapshot.get().collectedAt)
                .description("Unix time of the last successful job snapshot, zero before first success").register(registry);
        details = enabled ? MultiGauge.builder("terrakube.admin.action.run.updated.timestamp.seconds")
                .description("Last update of waiting approvals and latest failed workspace runs").register(registry) : null;
    }

    private long approvalAge() {
        long oldest = snapshot.get().oldestApproval;
        return oldest == 0 ? 0 : Math.max(0, Instant.now().getEpochSecond() - oldest);
    }

    private void collectActionRuns(List<MultiGauge.Row<?>> rows) {
        for (var run : jobs.findActionRuns()) {
            if (run.getLastUpdate() != null) {
                rows.add(MultiGauge.Row.of(Tags.of("reason", run.getStatus().name(),
                        "run_id", Integer.toString(run.getRunId()), "workspace", run.getWorkspaceName(),
                        "workspace_id", run.getWorkspaceId().toString(),
                        "trigger", JobOutcomeMetrics.trigger(run.getVia())), run.getLastUpdate().getTime() / 1000));
            }
        }
    }

    @Scheduled(fixedDelay = 60_000)
    public void refresh() {
        try {
            Map<JobStatus, Long> counts = new EnumMap<>(JobStatus.class);
            List<MultiGauge.Row<?>> rows = new ArrayList<>();
            Long oldest = read.execute(tx -> {
                long timestamp = 0;
                for (var summary : jobs.summarizeRetainedJobs()) {
                    counts.put(summary.getStatus(), summary.getTotal());
                    if (summary.getStatus() == JobStatus.waitingApproval && summary.getOldestUpdate() != null) {
                        timestamp = summary.getOldestUpdate().getTime() / 1000;
                    }
                }
                if (details != null) {
                    collectActionRuns(rows);
                }
                return timestamp;
            });
            if (details != null) {
                details.register(rows, true);
            }
            snapshot.set(new Snapshot(Map.copyOf(counts), oldest, Instant.now().getEpochSecond()));
        } catch (RuntimeException e) {
            log.warn("Could not refresh job metrics, retaining last successful snapshot", e);
        }
    }
}
