package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.text.ParseException;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Coordinates dispatching workspace drift check runs and opt-in auto-remediation runs after
 * the underlying {@link Job} row has been committed by {@link WorkspaceDriftJobWriter}.
 */
@Slf4j
@Service
public class WorkspaceDriftDispatchService {

    private final WorkspaceDriftJobWriter workspaceDriftJobWriter;
    private final ScheduleJobService scheduleJobService;
    private final JobRepository jobRepository;
    private final int remediateCooldownHours;

    @Autowired(required = false)
    private JobNotificationTrigger jobNotificationTrigger;

    public WorkspaceDriftDispatchService(
            WorkspaceDriftJobWriter workspaceDriftJobWriter,
            ScheduleJobService scheduleJobService,
            JobRepository jobRepository) {
        this(workspaceDriftJobWriter, scheduleJobService, jobRepository, 12, null);
    }

    @Autowired
    public WorkspaceDriftDispatchService(
            WorkspaceDriftJobWriter workspaceDriftJobWriter,
            ScheduleJobService scheduleJobService,
            JobRepository jobRepository,
            @Value("${io.terrakube.workspace.drift.remediateCooldownHours:12}") int remediateCooldownHours) {
        this(workspaceDriftJobWriter, scheduleJobService, jobRepository, remediateCooldownHours, null);
    }

    public WorkspaceDriftDispatchService(
            WorkspaceDriftJobWriter workspaceDriftJobWriter,
            ScheduleJobService scheduleJobService,
            JobRepository jobRepository,
            int remediateCooldownHours,
            JobNotificationTrigger jobNotificationTrigger) {
        this.workspaceDriftJobWriter = workspaceDriftJobWriter;
        this.scheduleJobService = scheduleJobService;
        this.jobRepository = jobRepository;
        this.remediateCooldownHours = remediateCooldownHours;
        this.jobNotificationTrigger = jobNotificationTrigger;
    }

    public Optional<Job> dispatchDriftCheck(Workspace workspace, String username) {
        Optional<Job> saved = workspaceDriftJobWriter.persistDriftCheckJob(workspace, username);
        saved.ifPresent(this::finalizeDispatch);
        return saved;
    }

    public Optional<Job> dispatchAutoRemediateIfEligible(Workspace workspace, int driftJobId) {
        if (workspace == null || workspace.isDeleted() || workspace.isLocked()
                || !workspace.isDriftDetectionEnabled()
                || !workspace.isDriftAutoRemediate()
                || workspace.isDriftAutoPaused()
                || workspace.getEffectiveExecutionMode() == ExecutionMode.local) {
            return Optional.empty();
        }

        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            log.debug("Skipping drift auto-remediation for workspace {} because active jobs exist: {}",
                    workspace.getName(), activeJobs);
            return Optional.empty();
        }

        // Prevent continuous remediation loops if an earlier remediation ran recently within cooldown.
        Optional<Job> latestRemediation = jobRepository.findFirstByWorkspaceAndViaAndTriggeredByJobIdIsNotNullOrderByIdDesc(
                workspace, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        if (latestRemediation.isPresent() && isRecentAutoRemediation(latestRemediation.get(), driftJobId)) {
            log.info("Skipping drift auto-remediation for workspace {} due to recent remediation job {} within {}h cooldown",
                    workspace.getName(), latestRemediation.get().getId(), remediateCooldownHours);
            return Optional.empty();
        }

        Optional<Job> remediationJob = workspaceDriftJobWriter.persistAutoRemediateJob(workspace, driftJobId);
        remediationJob.ifPresent(this::finalizeDispatch);
        return remediationJob;
    }

    private boolean isRecentAutoRemediation(Job latestRemediation, int driftJobId) {
        if (!JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue().equals(latestRemediation.getVia())) {
            return false;
        }
        if (latestRemediation.getTriggeredByJobId() == null) {
            return false;
        }
        if (latestRemediation.getTriggeredByJobId() == driftJobId) {
            return true;
        }
        if (remediateCooldownHours <= 0) {
            return false;
        }
        Date createdDate = latestRemediation.getCreatedDate();
        if (createdDate == null) {
            return false;
        }
        return (System.currentTimeMillis() - createdDate.getTime()) < (long) remediateCooldownHours * 3600_000L;
    }

    private void finalizeDispatch(Job job) {
        scheduleContext(job);
        if (jobNotificationTrigger != null) {
            try {
                jobNotificationTrigger.notifyStatusChanged(job);
            } catch (RuntimeException e) {
                log.warn("Could not send initial status notification for drift job {}: {}", job.getId(), e.getMessage());
            }
        }
    }

    private void scheduleContext(Job job) {
        try {
            // Writer methods persist and commit each Job in REQUIRES_NEW, so schedule the Quartz job immediately.
            scheduleJobService.createJobContext(job);
        } catch (ParseException | SchedulerException e) {
            log.error("Failed to schedule Quartz context for drift job {}: {}", job.getId(), e.getMessage(), e);
            throw new RuntimeException("Failed to schedule workspace drift job: " + e.getMessage(), e);
        }
    }
}
