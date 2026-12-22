package io.terrakube.api.plugin.scheduler.drift;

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
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftEvaluationJobTest {

    private WorkspaceRepository workspaceRepository;
    private JobRepository jobRepository;
    private WorkspaceDriftDispatchService dispatchService;
    private WorkspaceDriftEvaluationJob job;
    private Organization org;

    @BeforeEach
    void setUp() {
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        jobRepository = Mockito.mock(JobRepository.class);
        dispatchService = Mockito.mock(WorkspaceDriftDispatchService.class);
        job = new WorkspaceDriftEvaluationJob(
                workspaceRepository,
                jobRepository,
                dispatchService,
                50,
                100,
                5,
                2,
                12
        );
        org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");
    }

    private Workspace eligibleWorkspace(String name) {
        Workspace ws = new Workspace();
        ws.setId(UUID.randomUUID());
        ws.setName(name);
        ws.setOrganization(org);
        ws.setDriftDetectionEnabled(true);
        ws.setDriftScheduleMode(DriftScheduleMode.NIGHTLY_BATCH);
        ws.setDriftAutoPaused(false);
        ws.setExecutionMode(ExecutionMode.remote);
        ws.setLastJobStatus(JobStatus.completed);
        return ws;
    }

    @Test
    void dispatchesEligibleWorkspacesAndSkipsInheritedLocalOrIneligibleOnes() throws Exception {
        Workspace eligible = eligibleWorkspace("ws-eligible");
        Workspace locked = eligibleWorkspace("ws-locked");
        locked.setLocked(true);
        Workspace local = eligibleWorkspace("ws-local");
        local.setExecutionMode(ExecutionMode.local);
        Organization localOrg = new Organization();
        localOrg.setId(UUID.randomUUID());
        localOrg.setExecutionMode(ExecutionMode.local);
        Workspace inheritedLocal = eligibleWorkspace("ws-inherited-local");
        inheritedLocal.setOrganization(localOrg);
        inheritedLocal.setInheritExecutionMode(true);
        Workspace neverExecuted = eligibleWorkspace("ws-never");
        neverExecuted.setLastJobStatus(JobStatus.NeverExecuted);
        Workspace recentCheck = eligibleWorkspace("ws-recent");
        recentCheck.setDriftLastChecked(Date.from(Instant.now().minus(1, ChronoUnit.HOURS)));

        Job createdJob = new Job();
        createdJob.setId(1);
        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(workspaceRepository.findEligibleNightlyDriftCandidates(any(Date.class), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(eligible, locked, local, inheritedLocal, neverExecuted, recentCheck),
                        PageRequest.of(0, 50), 6));
        when(dispatchService.dispatchDriftCheck(eligible, "serviceAccount")).thenReturn(Optional.of(createdJob));

        job.execute(Mockito.mock(JobExecutionContext.class));

        verify(dispatchService, times(1)).dispatchDriftCheck(eligible, "serviceAccount");
        verify(dispatchService, never()).dispatchDriftCheck(eq(locked), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(local), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(inheritedLocal), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(neverExecuted), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(recentCheck), any());
    }

    @Test
    void skipsExecutionAndSchedulesUniqueFollowUpEvenWhenRunningFromFollowUpTrigger() throws Exception {
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobDetail jobDetail = Mockito.mock(JobDetail.class);
        Trigger runningFollowUp = Mockito.mock(Trigger.class);
        when(runningFollowUp.getKey()).thenReturn(new TriggerKey("TerrakubeV2_WorkspaceDriftEvaluation_FollowUp_1"));
        when(runningFollowUp.getNextFireTime()).thenReturn(new Date());

        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getJobDetail()).thenReturn(jobDetail);
        when(context.getTrigger()).thenReturn(runningFollowUp);
        when(jobDetail.getKey()).thenReturn(new JobKey("TerrakubeV2_WorkspaceDriftEvaluation"));
        Mockito.<List<? extends Trigger>>when(scheduler.getTriggersOfJob(jobDetail.getKey()))
                .thenReturn(List.of(runningFollowUp));
        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(5L);

        job.execute(context);

        verify(workspaceRepository, never()).findEligibleNightlyDriftCandidates(any(Date.class), any(), any(), any());
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
        verify(scheduler).scheduleJob(any(Trigger.class));
    }

    @Test
    void stopsAtMaxJobsPerRunAndSchedulesFollowUp() throws Exception {
        WorkspaceDriftEvaluationJob capped = new WorkspaceDriftEvaluationJob(
                workspaceRepository, jobRepository, dispatchService, 50, 1, 5, 2, 12);

        Workspace ws1 = eligibleWorkspace("ws-1");
        Workspace ws2 = eligibleWorkspace("ws-2");
        Job created = new Job();
        created.setId(2);

        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobDetail jobDetail = Mockito.mock(JobDetail.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getJobDetail()).thenReturn(jobDetail);
        when(jobDetail.getKey()).thenReturn(new JobKey("TerrakubeV2_WorkspaceDriftEvaluation"));
        Mockito.<List<? extends Trigger>>when(scheduler.getTriggersOfJob(jobDetail.getKey())).thenReturn(List.of());

        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(workspaceRepository.findEligibleNightlyDriftCandidates(any(Date.class), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(ws1, ws2)));
        when(dispatchService.dispatchDriftCheck(ws1, "serviceAccount")).thenReturn(Optional.of(created));

        capped.execute(context);

        verify(dispatchService).dispatchDriftCheck(ws1, "serviceAccount");
        verify(dispatchService, never()).dispatchDriftCheck(eq(ws2), any());
        verify(scheduler).scheduleJob(any(Trigger.class));
    }

    @Test
    void advancesCursorAndContinuesWhenOneWorkspaceThrows() throws Exception {
        WorkspaceDriftEvaluationJob paged = new WorkspaceDriftEvaluationJob(
                workspaceRepository, jobRepository, dispatchService, 1, 100, 5, 2, 12);

        Workspace ws1 = eligibleWorkspace("ws-1");
        Workspace ws2 = eligibleWorkspace("ws-2");
        Job created2 = new Job();
        created2.setId(9);

        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(workspaceRepository.findEligibleNightlyDriftCandidates(any(Date.class), any(), any(), eq(PageRequest.of(0, 1))))
                .thenReturn(new PageImpl<>(List.of(ws1), PageRequest.of(0, 1), 2))
                .thenReturn(new PageImpl<>(List.of(ws2), PageRequest.of(0, 1), 1));
        when(dispatchService.dispatchDriftCheck(ws1, "serviceAccount"))
                .thenThrow(new IllegalStateException("Transient failure"));
        when(dispatchService.dispatchDriftCheck(ws2, "serviceAccount"))
                .thenReturn(Optional.of(created2));

        paged.execute(Mockito.mock(JobExecutionContext.class));

        verify(workspaceRepository, times(2))
                .findEligibleNightlyDriftCandidates(any(Date.class), any(), any(), eq(PageRequest.of(0, 1)));
        verify(dispatchService).dispatchDriftCheck(ws1, "serviceAccount");
        verify(workspaceRepository).findEligibleNightlyDriftCandidates(
                any(Date.class), eq(ws1.getId()), eq(ws1.getDriftLastChecked()), eq(PageRequest.of(0, 1)));
        verify(dispatchService).dispatchDriftCheck(ws2, "serviceAccount");
    }
}
