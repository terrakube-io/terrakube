package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.policy.PolicyResolutionService;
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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
    private static final String SERVICE_ACCOUNT = "serviceAccount";

    private static final String DRIFT_PLAN_TCL = """
            flow:
              - type: "terraformPlan"
                name: "Drift Detection Plan"
                step: 100
            """;

    private static final String REMEDIATE_APPLY_TCL = """
            flow:
              - type: "terraformPlan"
                name: "Drift Remediation Plan"
                step: 100
              - type: "terraformApply"
                name: "Drift Remediation Apply"
                requireSavedPlan: true
                step: 200
            """;

    private final JobCreationWriter jobCreationWriter;
    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final TemplateRepository templateRepository;
    private final int remediateCooldownHours;
    private final DriftCheckAdmission admission;

    private final PolicyResolutionService policyResolutionService;

    @Autowired
    public WorkspaceDriftJobWriter(
            JobCreationWriter jobCreationWriter,
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            TemplateRepository templateRepository,
            PolicyResolutionService policyResolutionService,
            DriftCheckAdmission admission,
            @Value("${io.terrakube.workspace.drift.remediateCooldownHours:12}") int remediateCooldownHours) {
        this.jobCreationWriter = jobCreationWriter;
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.templateRepository = templateRepository;
        this.policyResolutionService = policyResolutionService;
        this.admission = admission;
        this.remediateCooldownHours = remediateCooldownHours;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<Job> persistDriftCheckJob(Workspace workspace, String username) {
        if (workspace == null || workspace.getId() == null || workspace.getOrganization() == null) {
            return Optional.empty();
        }
        if (!admission.hasCapacityUnderLock()) {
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
        Job probe = buildBaseJob(workspace, REMEDIATE_APPLY_TCL, SERVICE_ACCOUNT,
                JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        try {
            jobCreationWriter.lock(probe);
        } catch (IllegalArgumentException e) {
            log.warn("Skipping drift auto-remediation for workspace {}: {}", workspace.getId(), e.getMessage());
            return Optional.empty();
        }

        Workspace locked = workspaceRepository.findById(workspace.getId()).orElse(workspace);
        // An after-commit callback can run after another check has already superseded its result.
        if (!Integer.valueOf(triggerJobId).equals(locked.getDriftJobId())
                || !DriftCheckService.DRIFTED.equals(locked.getDriftStatus())) {
            return Optional.empty();
        }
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

        Optional<Job> candidate = remediationJob(locked, probe);
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        Job job = candidate.get();
        job.setTriggeredByJobId(triggerJobId);
        Job saved = jobCreationWriter.create(job);
        log.info("Persisted drift auto-remediation job {} (triggered by job {}) for Workspace {}",
                saved.getId(), triggerJobId, locked.getName());
        return Optional.of(saved);
    }

    private Optional<Job> remediationJob(Workspace locked, Job probe) {
        Optional<Template> defaultTemplate = resolveOrgDefaultTemplate(locked);
        Job job;
        if (defaultTemplate.isPresent()) {
            String tcl = defaultTemplate.get().getTcl();
            if (!TclService.isValidAutoRemediateFlow(tcl, locked.isRequireApproveToApply())) {
                log.warn("Unsafe drift remediation template for workspace {}", locked.getId());
                return Optional.empty();
            }
            // Pin the validated definition. A later template edit must not change this run.
            job = buildBaseJob(locked, null, SERVICE_ACCOUNT, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
            job.setTcl(tcl);
        } else {
            probe.setWorkspace(locked);
            probe.setOrganization(locked.getOrganization());
            if (locked.isRequireApproveToApply()
                    || (locked.getDefaultTemplate() != null && !locked.getDefaultTemplate().isBlank())
                    || !policyResolutionService.resolvePoliciesForJob(probe).isEmpty()) {
                log.warn("Drift remediation requires a valid configured template for workspace {}", locked.getId());
                return Optional.empty();
            }
            job = probe;
        }
        return Optional.of(job);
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
        } catch (IllegalArgumentException _) {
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
        return latestRemediation.getCreatedDate().toInstant()
                .isAfter(Instant.now().minus(remediateCooldownHours, ChronoUnit.HOURS));
    }

    private static Job buildBaseJob(Workspace workspace, String tcl, String username, String via) {
        String actor = (username != null && !username.isBlank()) ? username : SERVICE_ACCOUNT;
        var now = java.util.Date.from(Instant.now());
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
