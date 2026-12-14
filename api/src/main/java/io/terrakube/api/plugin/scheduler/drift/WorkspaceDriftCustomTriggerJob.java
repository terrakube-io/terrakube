package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.quartz.CronExpression;
import org.quartz.CronTrigger;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Quartz job fired by a per-workspace custom cron trigger for workspaces configured with
 * {@link DriftScheduleMode#CUSTOM}.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
public class WorkspaceDriftCustomTriggerJob implements org.quartz.Job {

    public static final String WORKSPACE_ID = "workspaceId";

    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final WorkspaceDriftDispatchService workspaceDriftDispatchService;
    private final ScheduleJobService scheduleJobService;
    private final int maxActiveJobs;
    private final int minCustomIntervalMinutes;

    public WorkspaceDriftCustomTriggerJob(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService) {
        this(workspaceRepository, jobRepository, workspaceDriftDispatchService, null, 5, 15);
    }

    @Autowired
    public WorkspaceDriftCustomTriggerJob(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService,
            ScheduleJobService scheduleJobService,
            @Value("${io.terrakube.workspace.drift.maxActiveJobs:5}") int maxActiveJobs,
            @Value("${io.terrakube.workspace.drift.minCustomIntervalMinutes:15}") int minCustomIntervalMinutes) {
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.workspaceDriftDispatchService = workspaceDriftDispatchService;
        this.scheduleJobService = scheduleJobService;
        this.maxActiveJobs = maxActiveJobs;
        this.minCustomIntervalMinutes = minCustomIntervalMinutes;
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        JobDataMap dataMap = context.getJobDetail().getJobDataMap();
        String workspaceIdRaw = dataMap.getString(WORKSPACE_ID);
        if (workspaceIdRaw == null || workspaceIdRaw.isBlank()) {
            return;
        }

        UUID workspaceId;
        try {
            workspaceId = UUID.fromString(workspaceIdRaw);
        } catch (IllegalArgumentException e) {
            log.warn("Invalid workspaceId {} in custom drift trigger", workspaceIdRaw);
            return;
        }

        Workspace workspace = workspaceRepository.findByIdWithExecutionHierarchy(workspaceId).orElse(null);
        if (workspace == null || workspace.isDeleted()
                || !workspace.isDriftDetectionEnabled()
                || workspace.getDriftScheduleMode() != DriftScheduleMode.CUSTOM) {
            log.debug("Deleting stale custom drift trigger for workspace {}: missing, deleted, or CUSTOM disabled",
                    workspaceIdRaw);
            deleteTriggerQuietly(workspaceIdRaw);
            return;
        }

        if (context.getTrigger() instanceof CronTrigger cronTrigger) {
            String triggerCron = cronTrigger.getCronExpression();
            String configuredCron = workspace.getDriftCron() != null ? workspace.getDriftCron().trim() : null;
            String normalizedConfiguredCron = null;
            if (configuredCron != null && !configuredCron.isBlank()) {
                try {
                    normalizedConfiguredCron = new CronExpression(configuredCron).getCronExpression();
                } catch (ParseException e) {
                    normalizedConfiguredCron = configuredCron;
                }
            }
            String resolvedZone = (workspace.getDriftTimezone() != null && !workspace.getDriftTimezone().isBlank())
                    ? workspace.getDriftTimezone().trim()
                    : "UTC";
            TimeZone configuredTz = TimeZone.getTimeZone(ZoneId.of(resolvedZone));
            boolean cronMatches = Objects.equals(normalizedConfiguredCron, triggerCron);
            boolean tzMatches = cronTrigger.getTimeZone() == null
                    || Objects.equals(configuredTz.getID(), cronTrigger.getTimeZone().getID());
            if (normalizedConfiguredCron == null || !cronMatches || !tzMatches) {
                log.info("Custom drift trigger (cron='{}', tz='{}') does not match workspace {} (cron='{}', tz='{}'); resyncing",
                        triggerCron,
                        cronTrigger.getTimeZone() != null ? cronTrigger.getTimeZone().getID() : null,
                        workspace.getName(), normalizedConfiguredCron, resolvedZone);
                if (scheduleJobService != null && normalizedConfiguredCron != null) {
                    try {
                        scheduleJobService.createWorkspaceDriftTrigger(
                                workspaceIdRaw, normalizedConfiguredCron, resolvedZone);
                    } catch (ParseException | SchedulerException e) {
                        log.warn("Failed to resync stale custom drift trigger for workspace {}: {}",
                                workspaceIdRaw, e.getMessage());
                    }
                }
                return;
            }
        }

        if (workspace.isLocked() || workspace.isDriftAutoPaused()
                || workspace.getEffectiveExecutionMode() == ExecutionMode.local
                || JobStatus.NeverExecuted.equals(workspace.getLastJobStatus())) {
            log.debug("Skipping custom drift check for workspace {}: temporarily ineligible (locked/paused/local/never-executed)",
                    workspace.getName());
            return;
        }

        if (minCustomIntervalMinutes > 0 && isWithinCooldown(workspace.getDriftLastChecked(), minCustomIntervalMinutes)) {
            log.debug("Skipping custom drift check for workspace {} within {}m cooldown",
                    workspace.getName(), minCustomIntervalMinutes);
            return;
        }

        if (maxActiveJobs > 0) {
            long activeDriftJobs = jobRepository.countByViaAndStatusIn(
                    JobVia.WORKSPACE_DRIFT.getValue(),
                    List.of(JobStatus.pending, JobStatus.queue, JobStatus.running));
            if (activeDriftJobs >= maxActiveJobs) {
                log.warn("Skipping custom drift check for workspace {}: active drift jobs ({}) at ceiling ({})",
                        workspace.getName(), activeDriftJobs, maxActiveJobs);
                return;
            }
        }

        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            log.debug("Skipping custom drift check for workspace {} because active jobs exist: {}",
                    workspace.getName(), activeJobs);
            return;
        }

        workspaceDriftDispatchService.dispatchDriftCheck(workspace, "serviceAccount");
    }

    private void deleteTriggerQuietly(String workspaceId) {
        if (scheduleJobService == null) {
            return;
        }
        try {
            scheduleJobService.deleteWorkspaceDriftTrigger(workspaceId);
        } catch (SchedulerException e) {
            log.debug("Could not delete custom drift trigger for workspace {}: {}", workspaceId, e.getMessage());
        }
    }

    private static boolean isWithinCooldown(Date driftLastChecked, int minutes) {
        if (minutes <= 0 || driftLastChecked == null) {
            return false;
        }
        return (System.currentTimeMillis() - driftLastChecked.getTime()) < (long) minutes * 60_000L;
    }
}
