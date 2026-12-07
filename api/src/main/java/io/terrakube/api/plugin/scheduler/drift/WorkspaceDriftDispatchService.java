package io.terrakube.api.plugin.scheduler.drift;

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

    public WorkspaceDriftDispatchService(
            WorkspaceDriftJobWriter workspaceDriftJobWriter,
            ScheduleJobService scheduleJobService,
            JobRepository jobRepository) {
        this(workspaceDriftJobWriter, scheduleJobService, jobRepository, 12);
    }

    @Autowired
    public WorkspaceDriftDispatchService(
            WorkspaceDriftJobWriter workspaceDriftJobWriter,
            ScheduleJobService scheduleJobService,
            JobRepository jobRepository,
            @Value("${io.terrakube.workspace.drift.remediateCooldownHours:12}") int remediateCooldownHours) {
        this.workspaceDriftJobWriter = workspaceDriftJobWriter;
        this.scheduleJobService = scheduleJobService;
        this.jobRepository = jobRepository;
        this.remediateCooldownHours = remediateCooldownHours;
    }

    public Job dispatchDriftCheck(Workspace workspace, String username) {
        Job job = workspaceDriftJobWriter.persistDriftCheckJob(workspace, username);
        scheduleContext(job);
        return job;
    }

    public Optional<Job> dispatchAutoRemediateIfEligible(Workspace workspace, int driftJobId) {
        if (workspace == null || workspace.isDeleted() || workspace.isLocked()
                || !workspace.isDriftAutoRemediate()
                || Boolean.TRUE.equals(workspace.getDriftAutoPaused())
                || workspace.getExecutionMode() == ExecutionMode.local) {
            return Optional.empty();
        }

        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            log.debug("Skipping drift auto-remediation for workspace {} because active jobs exist: {}",
                    workspace.getName(), activeJobs);
            return Optional.empty();
        }

        // Prevent continuous remediation loops if an earlier remediation ran recently within cooldown.
        Optional<Job> latestJob = jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace);
        if (latestJob.isPresent() && isRecentAutoRemediation(latestJob.get(), driftJobId)) {
            log.info("Skipping drift auto-remediation for workspace {} due to recent remediation job {} within {}h cooldown",
                    workspace.getName(), latestJob.get().getId(), remediateCooldownHours);
            return Optional.empty();
        }

        Job remediationJob = workspaceDriftJobWriter.persistAutoRemediateJob(workspace, driftJobId);
        scheduleContext(remediationJob);
        return Optional.of(remediationJob);
    }

    private boolean isRecentAutoRemediation(Job latestJob, int driftJobId) {
        if (!JobVia.WORKSPACE_DRIFT.getValue().equals(latestJob.getVia())) {
            return false;
        }
        if (latestJob.getTriggeredByJobId() == null) {
            return false;
        }
        if (latestJob.getTriggeredByJobId() == driftJobId) {
            return true;
        }
        if (remediateCooldownHours <= 0) {
            return false;
        }
        Date createdDate = latestJob.getCreatedDate();
        if (createdDate == null) {
            return false;
        }
        return (System.currentTimeMillis() - createdDate.getTime()) < (long) remediateCooldownHours * 3600_000L;
    }

    private void scheduleContext(Job job) {
        try {
            scheduleJobService.createJobContext(job);
        } catch (ParseException | SchedulerException e) {
            log.error("Failed to schedule Quartz context for drift job {}: {}", job.getId(), e.getMessage(), e);
            throw new RuntimeException("Failed to schedule workspace drift job: " + e.getMessage(), e);
        }
    }
}
