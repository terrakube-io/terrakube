package io.terrakube.api.plugin.scheduler.drift;

import java.time.Instant;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * A terminal job may never be reconciled again. If recording its outcome and enqueuing
 * notifications rolls back, retain the job ID for the clustered outbox poller.
 */
@Slf4j
@Service
public class DriftRecordingService {
    private final DriftCheckService checks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate independent;

    public DriftRecordingService(DriftCheckService checks, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.checks = checks;
        this.jdbc = jdbc;
        this.independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void recordOrQueue(int jobId, boolean failure) {
        try {
            recordOutcome(jobId, failure);
        } catch (RuntimeException ex) {
            log.warn("Drift recording failed for job {}, scheduling retry", jobId, ex);
            enqueue(jobId, failure);
        }
    }

    private void recordOutcome(int jobId, boolean failure) {
        if (failure) {
            checks.recordFailure(jobId);
        } else {
            checks.record(jobId);
        }
    }

    private void enqueue(int jobId, boolean failure) {
        try {
            // May be running in afterCommit, where the original connection is still bound.
            independent.executeWithoutResult(status -> jdbc.update(
                    "insert into drift_record_retry (job_id, failed_run, due_at) values (?, ?, ?)",
                    jobId, failure, Instant.now().toEpochMilli()));
        } catch (DuplicateKeyException _) {
            log.debug("Drift recording already queued for job {}", jobId);
        } catch (RuntimeException ex) {
            log.error("Could not persist drift retry for job {}", jobId, ex);
        }
    }

    private record Pending(int jobId, boolean failure, int attempts) {}

    public void retryPending(int batchSize) {
        List<Pending> due = jdbc.query(connection -> {
            var query = connection.prepareStatement(
                    "select job_id, failed_run, attempts from drift_record_retry where due_at <= ? order by due_at, job_id");
            query.setLong(1, Instant.now().toEpochMilli());
            query.setMaxRows(batchSize);
            return query;
        }, (rs, row) -> new Pending(rs.getInt(1), rs.getBoolean(2), rs.getInt(3)));
        for (Pending retry : due) {
            retry(retry);
        }
    }

    private void retry(Pending pending) {
        try {
            // A crash between commit and deletion is safe: DriftCheckService claims each job once.
            recordOutcome(pending.jobId(), pending.failure());
            jdbc.update("delete from drift_record_retry where job_id = ?", pending.jobId());
        } catch (RuntimeException ex) {
            long delaySeconds = Math.min(3600L, 30L << Math.min(7, pending.attempts()));
            jdbc.update("update drift_record_retry set attempts = attempts + 1, due_at = ? where job_id = ?",
                    Instant.now().plusSeconds(delaySeconds).toEpochMilli(), pending.jobId());
            log.warn("Drift recording for job {} will retry in {}s", pending.jobId(), delaySeconds, ex);
        }
    }
}
