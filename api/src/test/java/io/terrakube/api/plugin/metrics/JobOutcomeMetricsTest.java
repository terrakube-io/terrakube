package io.terrakube.api.plugin.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import static org.assertj.core.api.Assertions.assertThat;

class JobOutcomeMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final JobOutcomeMetrics metrics = new JobOutcomeMetrics(registry);

    @Test
    void onlyTransitionsIntoTerminalStatesCount() {
        for (JobStatus status : JobStatus.values()) {
            metrics.committed("Github", status, status);
            metrics.committed("Github", null, status);
            metrics.committed("Github", JobStatus.running, status);
            var search = registry.find("terrakube.job.outcomes").tags("trigger", "Github", "outcome", status.name());
            if (status.isTerminal()) {
                assertThat(search.counter().count()).isEqualTo(1);
            } else {
                assertThat(search.counter()).isNull();
            }
        }
    }

    @Test
    void recordsTheCommittedWriteOnlyAndBoundsUnknownTriggers() {
        var failures = registry.get("terrakube.job.outcomes").tags("trigger", "unknown", "outcome", "failed").counter();
        for (boolean commit : new boolean[]{false, true}) {
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                Job job = new Job();
                job.setVia("custom-trigger");
                job.setStatus(JobStatus.failed);
                metrics.afterWrite(job, JobStatus.running);
                assertThat(failures.count()).isZero();
                if (commit) {
                    TransactionSynchronizationUtils.triggerAfterCommit();
                }
            } finally {
                TransactionSynchronizationManager.clear();
            }
        }
        assertThat(failures.count()).isEqualTo(1);
        assertThat(registry.find("terrakube.job.outcomes").tag("trigger", "custom-trigger").counter()).isNull();
    }
}
