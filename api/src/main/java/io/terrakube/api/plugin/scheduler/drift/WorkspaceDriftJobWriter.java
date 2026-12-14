package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Persists drift-detection and auto-remediation {@link Job} rows in independent {@code REQUIRES_NEW} transactions
 * using {@link JobCreationWriter} org/workspace locks before Quartz triggers are scheduled.
 */
@Slf4j
@Service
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

    private final JobCreationWriter jobCreationWriter;
    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final int remediateCooldownHours;

    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository) {
        this(jobCreationWriter, workspaceRepository, jobRepository, 12);
    }

    @Autowired
    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            @Value("${io.terrakube.workspace.drift.remediateCooldownHours:12}") int remediateCooldownHours) {
        this.jobCreationWriter = jobCreationWriter;
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.remediateCooldownHours = remediateCooldownHours;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Job> persistDriftCheckJob(Workspace workspace, String username) {
        if (workspace == null || workspace.getId() == null || workspace.getOrganization() == null) {
            return Optional.empty();
        }
        Job job = buildBaseJob(workspace, DRIFT_PLAN_TCL, username, JobVia.WORKSPACE_DRIFT.getValue());
        jobCreationWriter.lock(job);

        Workspace locked = workspaceRepository.findById(workspace.getId()).orElse(workspace);
        if (locked.isDeleted() || locked.isLocked()
                || locked.getEffectiveExecutionMode() == ExecutionMode.local) {
            log.debug("Skipping drift check creation for workspace {} under lock (deleted/locked/local)",
                    locked.getName());
            return Optional.empty();
        }
        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(locked.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            log.debug("Skipping drift check creation for workspace {} under lock because active jobs exist: {}",
                    locked.getName(), activeJobs);
            return Optional.empty();
        }

        job.setWorkspace(locked);
        job.setOrganization(locked.getOrganization());
        Job saved = jobCreationWriter.create(job);
        log.info("Persisted drift detection job {} for Workspace {}", saved.getId(), locked.getName());
        return Optional.of(saved);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Job> persistAutoRemediateJob(Workspace workspace, int triggerJobId) {
        if (workspace == null || workspace.getId() == null || workspace.getOrganization() == null) {
            return Optional.empty();
        }
        Job probe = buildBaseJob(workspace, REMEDIATE_APPLY_TCL, "serviceAccount",
                JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        jobCreationWriter.lock(probe);

        Workspace locked = workspaceRepository.findById(workspace.getId()).orElse(workspace);
        if (locked.isDeleted() || locked.isLocked()
                || !locked.isDriftDetectionEnabled()
                || !locked.isDriftAutoRemediate()
                || locked.isDriftAutoPaused()
                || locked.getEffectiveExecutionMode() == ExecutionMode.local) {
            return Optional.empty();
        }
        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(locked.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            return Optional.empty();
        }
        Optional<Job> recentRemediation = jobRepository.findFirstByWorkspaceAndViaAndTriggeredByJobIdIsNotNullOrderByIdDesc(
                locked, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        if (recentRemediation.isPresent() && isWithinCooldown(recentRemediation.get(), triggerJobId)) {
            return Optional.empty();
        }

        String tcl = locked.isRequireApproveToApply() ? REMEDIATE_APPROVE_APPLY_TCL : REMEDIATE_APPLY_TCL;
        Job job = buildBaseJob(locked, tcl, "serviceAccount", JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        job.setTriggeredByJobId(triggerJobId);
        Job saved = jobCreationWriter.create(job);
        log.info("Persisted drift auto-remediation job {} (triggered by job {}) for Workspace {}",
                saved.getId(), triggerJobId, locked.getName());
        return Optional.of(saved);
    }

    private boolean isWithinCooldown(Job latestRemediation, int triggerJobId) {
        if (latestRemediation.getTriggeredByJobId() != null
                && latestRemediation.getTriggeredByJobId() == triggerJobId) {
            return true;
        }
        if (remediateCooldownHours <= 0 || latestRemediation.getCreatedDate() == null) {
            return false;
        }
        return (System.currentTimeMillis() - latestRemediation.getCreatedDate().getTime())
                < (long) remediateCooldownHours * 3600_000L;
    }

    private static Job buildBaseJob(Workspace workspace, String tcl, String username, String via) {
        String actor = (username != null && !username.isBlank()) ? username : "serviceAccount";
        Date now = new Date();
        Job job = new Job();
        job.setTcl(Base64.getEncoder().encodeToString(tcl.getBytes(StandardCharsets.UTF_8)));
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.pending);
        job.setVia(via);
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
