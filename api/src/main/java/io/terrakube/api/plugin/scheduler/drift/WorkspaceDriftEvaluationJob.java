package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.Job;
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
import java.util.Date;
import java.util.List;
import java.util.Optional;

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

            int pageNumber = 0;
            int dispatchedJobs = 0;
            boolean hitLimit = false;
            Page<Workspace> workspacePage;

            Date cooldownCutoff = cooldownHours > 0
                    ? Date.from(Instant.now().minus(cooldownHours, ChronoUnit.HOURS))
                    : Date.from(Instant.now().plus(1, ChronoUnit.DAYS));

            do {
                workspacePage = workspaceRepository.findEligibleNightlyDriftCandidates(
                        cooldownCutoff, PageRequest.of(pageNumber, batchSize));
                for (Workspace workspace : workspacePage.getContent()) {
                    if (maxJobsPerRun > 0 && dispatchedJobs >= maxJobsPerRun) {
                        log.info("Reached maximum workspace drift jobs limit ({}) for this run; scheduling follow-up",
                                maxJobsPerRun);
                        scheduleFollowUpTrigger(context);
                        hitLimit = true;
                        break;
                    }

                    if (maxActiveJobs > 0 && activeDriftJobs >= maxActiveJobs) {
                        log.info("Active workspace drift jobs reached ceiling ({}); scheduling follow-up in {} min",
                                maxActiveJobs, followUpDelayMinutes);
                        scheduleFollowUpTrigger(context);
                        hitLimit = true;
                        break;
                    }

                    if (!isEligibleForCheck(workspace)) {
                        continue;
                    }

                    if (workspaceDriftDispatchService.dispatchDriftCheck(workspace, "serviceAccount").isPresent()) {
                        dispatchedJobs++;
                        activeDriftJobs++;
                    }
                }

                if (hitLimit) {
                    break;
                }
                pageNumber++;
            } while (workspacePage.hasNext());

            log.info("WorkspaceDriftEvaluationJob completed: dispatched {} jobs across {} scanned pages",
                    dispatchedJobs, pageNumber);
        } catch (Exception e) {
            log.error("Error during WorkspaceDriftEvaluationJob execution: {}", e.getMessage(), e);
            throw new JobExecutionException(e);
        }
    }

    private boolean isEligibleForCheck(Workspace workspace) {
        if (workspace.isDeleted() || workspace.isLocked()
                || workspace.isDriftAutoPaused()
                || workspace.getEffectiveExecutionMode() == ExecutionMode.local
                || JobStatus.NeverExecuted.equals(workspace.getLastJobStatus())) {
            return false;
        }

        if (isWithinCooldown(workspace.getDriftLastChecked(), cooldownHours)) {
            log.debug("Skipping drift check for workspace {} because driftLastChecked={} is within cooldown",
                    workspace.getName(), workspace.getDriftLastChecked());
            return false;
        }

        Optional<Job> latestJob = jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace);
        if (latestJob.isPresent()) {
            Job job = latestJob.get();
            boolean driftOrCompleted = JobVia.WORKSPACE_DRIFT.getValue().equals(job.getVia())
                    || JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue().equals(job.getVia())
                    || job.getStatus() == JobStatus.completed
                    || job.getStatus() == JobStatus.noChanges;
            Date refDate = job.getUpdatedDate() != null ? job.getUpdatedDate() : job.getCreatedDate();
            if (driftOrCompleted && isWithinCooldown(refDate, cooldownHours)) {
                log.debug("Skipping drift check for workspace {} due to recent run {} at {}",
                        workspace.getName(), job.getId(), refDate);
                return false;
            }
        }

        return true;
    }

    private boolean isWithinCooldown(Date timestamp, int hours) {
        if (hours <= 0 || timestamp == null) {
            return false;
        }
        return (System.currentTimeMillis() - timestamp.getTime()) < (long) hours * 3600_000L;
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
                        .startAt(Date.from(Instant.now().plus(followUpDelayMinutes, ChronoUnit.MINUTES)))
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
