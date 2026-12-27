package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Serializes admission across organizations and API replicas until the pending job commits. */
@Component
public class DriftCheckAdmission {

    private final JdbcTemplate jdbc;
    private final JobRepository jobs;
    private final int maxActiveJobs;

    public DriftCheckAdmission(JdbcTemplate jdbc, JobRepository jobs,
            @Value("${io.terrakube.workspace.drift.maxActiveJobs:5}") int maxActiveJobs) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.maxActiveJobs = maxActiveJobs;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasCapacityUnderLock() {
        if (maxActiveJobs <= 0) {
            return true;
        }
        // A real update takes a row lock on all supported databases, including SQL Server.
        if (jdbc.update("update drift_check_admission set lock_bit = 1 - lock_bit where id = 1") != 1) {
            throw new IllegalStateException("Missing drift check admission lock");
        }
        return jobs.countByViaAndStatusIn(JobVia.WORKSPACE_DRIFT.getValue(),
                List.of(JobStatus.pending, JobStatus.queue, JobStatus.running)) < maxActiveJobs;
    }
}
