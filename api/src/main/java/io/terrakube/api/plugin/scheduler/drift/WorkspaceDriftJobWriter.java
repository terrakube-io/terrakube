package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.template.Template;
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
import java.util.UUID;

/**
 * Persists drift-detection and auto-remediation {@link Job} rows in independent {@code REQUIRES_NEW} transactions
 * using {@link JobCreationWriter} org/workspace locks before Quartz triggers are scheduled.
 *
 * <p>Auto-remediation plans and applies the workspace's configured branch HEAD (running the workspace's
 * {@code defaultTemplate} when set, or falling back to a fresh Plan &amp; Apply flow when approval is not required).
 * When {@code requireApproveToApply} is enabled, a {@code defaultTemplate} containing an {@code approval} step
 * with an explicit {@code team} is mandatory so approvals cannot be opened to all organization members.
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

    private final JobCreationWriter jobCreationWriter;
    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final TemplateRepository templateRepository;
    private final int remediateCooldownHours;

    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository) {
        this(jobCreationWriter, workspaceRepository, jobRepository, null, 12);
    }

    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            int remediateCooldownHours) {
        this(jobCreationWriter, workspaceRepository, jobRepository, null, remediateCooldownHours);
    }

    @Autowired
    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            TemplateRepository templateRepository,
            @Value("${io.terrakube.workspace.drift.remediateCooldownHours:12}") int remediateCooldownHours) {
        this.jobCreationWriter = jobCreationWriter;
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.templateRepository = templateRepository;
        this.remediateCooldownHours = remediateCooldownHours;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Job> persistDriftCheckJob(Workspace workspace, String username) {
        if (workspace == null || workspace.getId() == null || workspace.getOrganization() == null) {
            return Optional.empty();
        }
        Job job = buildBaseJob(workspace, DRIFT_PLAN_TCL, username, JobVia.WORKSPACE_DRIFT.getValue());
        try {
            jobCreationWriter.lock(job);
        } catch (IllegalArgumentException e) {
            log.warn("Skipping drift check creation for workspace {}: {}", workspace.getId(), e.getMessage());
            return Optional.empty();
        }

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
        try {
            jobCreationWriter.lock(probe);
        } catch (IllegalArgumentException e) {
            log.warn("Skipping drift auto-remediation for workspace {}: {}", workspace.getId(), e.getMessage());
            return Optional.empty();
        }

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

        Optional<Template> defaultTemplate = resolveOrgDefaultTemplate(locked);
        Job job;
        if (locked.isRequireApproveToApply()) {
            if (defaultTemplate.isEmpty() || !TclService.hasApprovalTeamBeforeApply(defaultTemplate.get().getTcl())) {
                log.warn("Skipping drift auto-remediation for workspace {} (requireApproveToApply is enabled without a default template containing an approval team)",
                        locked.getName());
                return Optional.empty();
            }
            job = buildBaseJob(locked, null, "serviceAccount", JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
            job.setTemplateReference(defaultTemplate.get().getId().toString());
        } else if (defaultTemplate.isPresent()
                && defaultTemplate.get().getTcl() != null
                && !defaultTemplate.get().getTcl().isBlank()
                && !TclService.isDriftCheckFlow(defaultTemplate.get().getTcl())) {
            job = buildBaseJob(locked, null, "serviceAccount", JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
            job.setTemplateReference(defaultTemplate.get().getId().toString());
        } else {
            job = buildBaseJob(locked, REMEDIATE_APPLY_TCL, "serviceAccount",
                    JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        }
        job.setTriggeredByJobId(triggerJobId);
        Job saved = jobCreationWriter.create(job);
        log.info("Persisted drift auto-remediation job {} (triggered by job {}) for Workspace {}",
                saved.getId(), triggerJobId, locked.getName());
        return Optional.of(saved);
    }

    private Optional<Template> resolveOrgDefaultTemplate(Workspace workspace) {
        if (templateRepository == null || workspace.getOrganization() == null
                || workspace.getDefaultTemplate() == null || workspace.getDefaultTemplate().isBlank()) {
            return Optional.empty();
        }
        try {
            UUID templateId = UUID.fromString(workspace.getDefaultTemplate().trim());
            return templateRepository.findById(templateId)
                    .filter(t -> t.getOrganization() != null
                            && workspace.getOrganization().getId().equals(t.getOrganization().getId()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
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
        if (tcl != null) {
            job.setTcl(Base64.getEncoder().encodeToString(tcl.getBytes(StandardCharsets.UTF_8)));
        }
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
