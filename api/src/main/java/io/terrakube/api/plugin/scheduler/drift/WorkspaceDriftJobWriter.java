package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;

/**
 * Persists drift-detection and auto-remediation {@link Job} rows in independent {@code REQUIRES_NEW} transactions
 * so the row is committed and visible to Quartz workers before triggers are scheduled.
 */
@Slf4j
@Service
@AllArgsConstructor
public class WorkspaceDriftJobWriter {

    private static final String DRIFT_PLAN_TCL =
            "flow:\n"
            + "  - type: \"terraformPlan\"\n"
            + "    name: \"Drift Detection Plan\"\n"
            + "    step: 100\n";

    private static final String REMEDIATE_APPLY_TCL =
            "flow:\n"
            + "  - type: \"terraformPlan\"\n"
            + "    name: \"Drift Remediation Plan\"\n"
            + "    step: 100\n"
            + "  - type: \"terraformApply\"\n"
            + "    name: \"Drift Remediation Apply\"\n"
            + "    step: 200\n";

    private static final String REMEDIATE_APPROVE_APPLY_TCL =
            "flow:\n"
            + "  - type: \"terraformPlan\"\n"
            + "    name: \"Drift Remediation Plan\"\n"
            + "    step: 100\n"
            + "  - type: \"approval\"\n"
            + "    name: \"Approve Drift Remediation\"\n"
            + "    step: 150\n"
            + "  - type: \"terraformApply\"\n"
            + "    name: \"Drift Remediation Apply\"\n"
            + "    step: 200\n";

    private final JobRepository jobRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Job persistDriftCheckJob(Workspace workspace, String username) {
        Job job = buildBaseJob(workspace, DRIFT_PLAN_TCL, username);
        job = jobRepository.save(job);
        log.info("Persisted drift detection job {} for Workspace {}", job.getId(), workspace.getName());
        return job;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Job persistAutoRemediateJob(Workspace workspace, int triggerJobId) {
        String tcl = workspace.isRequireApproveToApply() ? REMEDIATE_APPROVE_APPLY_TCL : REMEDIATE_APPLY_TCL;
        Job job = buildBaseJob(workspace, tcl, "serviceAccount");
        job.setTriggeredByJobId(triggerJobId);
        job = jobRepository.save(job);
        log.info("Persisted drift auto-remediation job {} (triggered by job {}) for Workspace {}",
                job.getId(), triggerJobId, workspace.getName());
        return job;
    }

    private static Job buildBaseJob(Workspace workspace, String tcl, String username) {
        String actor = (username != null && !username.isBlank()) ? username : "serviceAccount";
        Date now = new Date();
        Job job = new Job();
        job.setTcl(Base64.getEncoder().encodeToString(tcl.getBytes(StandardCharsets.UTF_8)));
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.pending);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        job.setRefresh(true);
        job.setRefreshOnly(false);
        job.setPlanChanges(true);
        job.setCreatedBy(actor);
        job.setUpdatedBy(actor);
        job.setCreatedDate(now);
        job.setUpdatedDate(now);
        return job;
    }
}
