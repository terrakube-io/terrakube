package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.quartz.CronTrigger;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftCustomTriggerJobTest {

    private WorkspaceRepository workspaceRepository;
    private JobRepository jobRepository;
    private WorkspaceDriftDispatchService dispatchService;
    private ScheduleJobService scheduleJobService;
    private WorkspaceDriftCustomTriggerJob triggerJob;
    private Workspace workspace;
    private Organization org;

    @BeforeEach
    void setUp() {
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        jobRepository = Mockito.mock(JobRepository.class);
        dispatchService = Mockito.mock(WorkspaceDriftDispatchService.class);
        scheduleJobService = Mockito.mock(ScheduleJobService.class);
        triggerJob = new WorkspaceDriftCustomTriggerJob(
                workspaceRepository, jobRepository, dispatchService, scheduleJobService, 5, 15);

        org = new Organization();
        org.setId(UUID.randomUUID());
        org.setExecutionMode(ExecutionMode.remote);

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("infra");
        workspace.setOrganization(org);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setDriftDetectionEnabled(true);
        workspace.setDriftScheduleMode(DriftScheduleMode.CUSTOM);
        workspace.setDriftCron("0 0 3 * * ?");
        workspace.setDriftTimezone("UTC");
        workspace.setLastJobStatus(JobStatus.completed);
    }

    private JobExecutionContext context(String cronExpression) {
        JobDataMap map = new JobDataMap();
        map.put(WorkspaceDriftCustomTriggerJob.WORKSPACE_ID, workspace.getId().toString());
        JobDetail detail = Mockito.mock(JobDetail.class);
        when(detail.getJobDataMap()).thenReturn(map);
        CronTrigger trigger = Mockito.mock(CronTrigger.class);
        when(trigger.getCronExpression()).thenReturn(cronExpression);
        JobExecutionContext ctx = Mockito.mock(JobExecutionContext.class);
        when(ctx.getJobDetail()).thenReturn(detail);
        when(ctx.getTrigger()).thenReturn(trigger);
        return ctx;
    }

    @Test
    void dispatchesWhenEligibleAndCronMatches() throws Exception {
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(dispatchService.dispatchDriftCheck(workspace, "serviceAccount")).thenReturn(Optional.of(new Job()));

        triggerJob.execute(context("0 0 3 * * ?"));

        verify(dispatchService).dispatchDriftCheck(workspace, "serviceAccount");
    }

    @Test
    void dispatchesLowercaseWeekdayCronNormalizedByQuartzWithoutResyncing() throws Exception {
        workspace.setDriftCron(" 0 0 6 ? * mon-fri ");
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(dispatchService.dispatchDriftCheck(workspace, "serviceAccount")).thenReturn(Optional.of(new Job()));

        // Quartz uppercases CronTrigger#getCronExpression()
        triggerJob.execute(context("0 0 6 ? * MON-FRI"));

        verify(dispatchService).dispatchDriftCheck(workspace, "serviceAccount");
        verify(scheduleJobService, never()).createWorkspaceDriftTrigger(any(), any(), any());
    }

    @Test
    void skipsWithoutDeletingTriggerOnTemporaryConditions() throws Exception {
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));

        org.setExecutionMode(ExecutionMode.local);
        workspace.setInheritExecutionMode(true);
        triggerJob.execute(context("0 0 3 * * ?"));

        workspace.setInheritExecutionMode(false);
        org.setExecutionMode(ExecutionMode.remote);
        workspace.setLocked(true);
        triggerJob.execute(context("0 0 3 * * ?"));

        workspace.setLocked(false);
        workspace.setDriftAutoPaused(true);
        triggerJob.execute(context("0 0 3 * * ?"));

        workspace.setDriftAutoPaused(false);
        workspace.setDriftLastChecked(new Date());
        triggerJob.execute(context("0 0 3 * * ?"));

        workspace.setDriftLastChecked(null);
        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(5L);
        triggerJob.execute(context("0 0 3 * * ?"));

        verify(scheduleJobService, never()).deleteWorkspaceDriftTrigger(any());
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }

    @Test
    void deletesTriggerOnlyWhenWorkspaceDeletedOrCustomDriftDisabled() throws Exception {
        workspace.setDriftDetectionEnabled(false);
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));

        triggerJob.execute(context("0 0 3 * * ?"));

        verify(scheduleJobService).deleteWorkspaceDriftTrigger(workspace.getId().toString());
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }

    @Test
    void resyncsTriggerOnTimezoneMismatchWithoutDispatching() throws Exception {
        workspace.setDriftTimezone("America/New_York");
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));

        JobExecutionContext ctx = context("0 0 3 * * ?");
        CronTrigger trigger = (CronTrigger) ctx.getTrigger();
        when(trigger.getTimeZone()).thenReturn(TimeZone.getTimeZone("UTC"));

        triggerJob.execute(ctx);

        verify(scheduleJobService).createWorkspaceDriftTrigger(
                workspace.getId().toString(), "0 0 3 * * ?", "America/New_York");
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }

    @Test
    void resyncsStaleTriggerCronWithoutDispatching() throws Exception {
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));

        triggerJob.execute(context("0 0 1 * * ?"));

        verify(scheduleJobService).createWorkspaceDriftTrigger(workspace.getId().toString(), "0 0 3 * * ?", "UTC");
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }
}
