package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Nightly batched Quartz job that dispatches plan-only drift detection runs for workspaces opted into
 * {@code NIGHTLY_BATCH} drift detection. Modeled after {@code PolicyDriftEvaluationJob} with bounded
 * batching, concurrency ceilings, follow-up waves, and cooldown/active-run guards.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
public class WorkspaceDriftEvaluationJob implements org.quartz.Job {

    private static final String FOLLOW_UP_TRIGGER_PREFIX = "TerrakubeV2_WorkspaceDriftEvaluation_FollowUp";

    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final WorkspaceDriftDispatchService workspaceDriftDispatchService;
    private final int batchSize;
    private final int maxJobsPerRun;
    private final int maxActiveJobs;
    private final int followUpDelayMinutes;
    private final int cooldownHours;

    public WorkspaceDriftEvaluationJob(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService) {
        this(workspaceRepository, jobRepository, workspaceDriftDispatchService, 50, 100, 5, 2, 12);
    }

    @Autowired
    public WorkspaceDriftEvaluationJob(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService,
            @Value("${io.terrakube.workspace.drift.batchSize:50}") int batchSize,
            @Value("${io.terrakube.workspace.drift.maxJobsPerRun:100}") int maxJobsPerRun,
            @Value("${io.terrakube.workspace.drift.maxActiveJobs:5}") int maxActiveJobs,
            @Value("${io.terrakube.workspace.drift.followUpDelayMinutes:2}") int followUpDelayMinutes,
            @Value("${io.terrakube.workspace.drift.cooldownHours:12}") int cooldownHours) {
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.workspaceDriftDispatchService = workspaceDriftDispatchService;
        this.batchSize = batchSize;
        this.maxJobsPerRun = maxJobsPerRun;
        this.maxActiveJobs = maxActiveJobs;
        this.followUpDelayMinutes = followUpDelayMinutes;
        this.cooldownHours = cooldownHours;
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        log.info("Starting WorkspaceDriftEvaluationJob scan (batchSize={}, maxJobsPerRun={}, maxActiveJobs={}, cooldownHours={})",
                batchSize, maxJobsPerRun, maxActiveJobs, cooldownHours);
        try {
            long activeDriftJobs = jobRepository.countByViaAndStatusIn(
                    JobVia.WORKSPACE_DRIFT.getValue(),
                    List.of(JobStatus.pending, JobStatus.queue, JobStatus.running));

            if (maxActiveJobs > 0 && activeDriftJobs >= maxActiveJobs) {
                log.info("Active workspace drift jobs ({}) meet or exceed ceiling ({}); scheduling follow-up in {} min",
                        activeDriftJobs, maxActiveJobs, followUpDelayMinutes);
                scheduleFollowUpTrigger(context);
                return;
            }

            scan(context, activeDriftJobs);
        } catch (Exception e) {
            log.error("Error during WorkspaceDriftEvaluationJob execution: {}", e.getMessage(), e);
            throw new JobExecutionException(e);
        }
    }

    private void scan(JobExecutionContext context, long activeDriftJobs) {
        int batchesScanned = 0;
        int dispatchedJobs = 0;
        Instant cutoff = cooldownHours > 0
                ? Instant.now().minus(cooldownHours, ChronoUnit.HOURS)
                : Instant.now().plus(1, ChronoUnit.DAYS);
        UUID lastId = null;
        java.util.Date lastChecked = null;
        Page<Workspace> page;
        do {
            page = workspaceRepository.findEligibleNightlyDriftCandidates(
                    java.util.Date.from(cutoff), lastId,
                    lastChecked, PageRequest.of(0, batchSize));
            batchesScanned++;
            for (Workspace workspace : page.getContent()) {
                if (limitReached(dispatchedJobs, activeDriftJobs)) {
                    log.info("Drift dispatch limit reached after {} jobs, scheduling follow-up", dispatchedJobs);
                    scheduleFollowUpTrigger(context);
                    return;
                }
                lastId = workspace.getId();
                lastChecked = workspace.getDriftLastChecked();
                if (isEligibleForCheck(workspace) && dispatch(workspace)) {
                    dispatchedJobs++;
                }
            }
        } while (!page.isEmpty() && page.hasNext());
        log.info("WorkspaceDriftEvaluationJob completed: dispatched {} jobs across {} scanned batches",
                dispatchedJobs, batchesScanned);
    }

    private boolean limitReached(int dispatchedJobs, long initiallyActive) {
        return (maxJobsPerRun > 0 && dispatchedJobs >= maxJobsPerRun)
                || (maxActiveJobs > 0 && initiallyActive + dispatchedJobs >= maxActiveJobs);
    }

    private boolean dispatch(Workspace workspace) {
        try {
            return workspaceDriftDispatchService.dispatchDriftCheck(workspace, "serviceAccount").isPresent();
        } catch (RuntimeException e) {
            log.error("Failed to dispatch nightly drift check for workspace {} ({}): {}",
                    workspace.getName(), workspace.getId(), e.getMessage(), e);
            return false;
        }
    }

    private boolean isEligibleForCheck(Workspace workspace) {
        if (workspace.isDeleted() || workspace.isLocked()
                || workspace.isDriftAutoPaused()
                || workspace.getEffectiveExecutionMode() == ExecutionMode.local
                || JobStatus.NeverExecuted.equals(workspace.getLastJobStatus())) {
            return false;
        }

        return cooldownHours <= 0 || workspace.getDriftLastChecked() == null
                || !workspace.getDriftLastChecked().toInstant().isAfter(Instant.now().minus(cooldownHours, ChronoUnit.HOURS));
    }

    private void scheduleFollowUpTrigger(JobExecutionContext context) {
        if (context == null || context.getScheduler() == null || context.getJobDetail() == null
                || followUpDelayMinutes <= 0) {
            return;
        }
        try {
            Scheduler scheduler = context.getScheduler();
            TriggerKey currentTriggerKey = context.getTrigger() != null ? context.getTrigger().getKey() : null;
            List<? extends Trigger> existingTriggers = scheduler.getTriggersOfJob(context.getJobDetail().getKey());
            boolean hasFutureFollowUp = existingTriggers != null && existingTriggers.stream()
                    .anyMatch(trigger -> trigger != null
                            && trigger.getKey() != null
                            && !trigger.getKey().equals(currentTriggerKey)
                            && trigger.getKey().getName().startsWith(FOLLOW_UP_TRIGGER_PREFIX)
                            && trigger.getNextFireTime() != null);
            if (!hasFutureFollowUp) {
                TriggerKey followUpKey = new TriggerKey(
                        FOLLOW_UP_TRIGGER_PREFIX + "_" + System.currentTimeMillis());
                Trigger followUpTrigger = TriggerBuilder.newTrigger()
                        .withIdentity(followUpKey)
                        .forJob(context.getJobDetail().getKey())
                        .startAt(java.util.Date.from(Instant.now().plus(followUpDelayMinutes, ChronoUnit.MINUTES)))
                        .build();
                scheduler.scheduleJob(followUpTrigger);
                log.info("Scheduled WorkspaceDriftEvaluationJob follow-up trigger {} in {} min",
                        followUpKey, followUpDelayMinutes);
            }
        } catch (Exception e) {
            log.warn("Could not schedule follow-up trigger for WorkspaceDriftEvaluationJob: {}", e.getMessage());
        }
    }
}
