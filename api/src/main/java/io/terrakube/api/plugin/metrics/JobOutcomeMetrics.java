package io.terrakube.api.plugin.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

@Component
@Slf4j
public class JobOutcomeMetrics {
    private static final String UNKNOWN = "unknown";
    private static final Set<String> TRIGGERS = new HashSet<>(Arrays.stream(JobVia.values()).map(JobVia::getValue).toList());
    private final MeterRegistry registry;

    public JobOutcomeMetrics(MeterRegistry registry) {
        this.registry = registry;
        // The OpenTelemetry agent exports counters only after an add, even for zero.
        // Seed each series so Prometheus can see the first transition after its baseline scrape.
        for (JobStatus status : JobStatus.values()) {
            if (status.isTerminal()) {
                TRIGGERS.forEach(trigger -> counter(trigger, status).increment(0));
                counter(UNKNOWN, status).increment(0);
            }
        }
    }

    static String trigger(String via) {
        return TRIGGERS.contains(via) ? via : UNKNOWN;
    }

    private Counter counter(String trigger, JobStatus status) {
        return registry.counter("terrakube.job.outcomes", "trigger", trigger, "outcome", status.name());
    }

    public void committed(String via, JobStatus before, JobStatus after) {
        if (isOutcome(before, after)) {
            incrementOutcome(via, after);
        }
    }

    private static boolean isOutcome(JobStatus before, JobStatus after) {
        return before != null && before != after && after != null && after.isTerminal();
    }

    private void incrementOutcome(String via, JobStatus after) {
        try {
            counter(trigger(via), after).increment();
        } catch (RuntimeException e) {
            log.warn("Could not record job outcome {}", after, e);
        }
    }

    // A repository call can own its transaction or participate in the caller's transaction.
    // Capture scalar values now, never retain a mutable entity in the callback.
    public void afterWrite(Job job, JobStatus before) {
        if (isOutcome(before, job.getStatus())) {
            afterWrite(job.getVia(), job.getStatus());
        }
    }

    // For conditional bulk writes the affected row count already proves the transition.
    public void afterWrite(String via, JobStatus after) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    incrementOutcome(via, after);
                }
            });
        } else {
            incrementOutcome(via, after);
        }
    }
}
