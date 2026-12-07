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
    void dispatchesEligibleWorkspacesAndSkipsIneligibleOnes() throws Exception {
        Workspace eligible = eligibleWorkspace("ws-eligible");
        Workspace locked = eligibleWorkspace("ws-locked");
        locked.setLocked(true);
        Workspace local = eligibleWorkspace("ws-local");
        local.setExecutionMode(ExecutionMode.local);
        Workspace neverExecuted = eligibleWorkspace("ws-never");
        neverExecuted.setLastJobStatus(JobStatus.NeverExecuted);
        Workspace activeJob = eligibleWorkspace("ws-active");
        Workspace recentCheck = eligibleWorkspace("ws-recent");
        recentCheck.setDriftLastChecked(Date.from(Instant.now().minus(1, ChronoUnit.HOURS)));

        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(workspaceRepository.findNightlyDriftCandidates(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(eligible, locked, local, neverExecuted, activeJob, recentCheck), PageRequest.of(0, 50), 6));
        when(jobRepository.findActiveJobIdsByWorkspace(eligible.getId().toString())).thenReturn(List.of());
        when(jobRepository.findActiveJobIdsByWorkspace(activeJob.getId().toString())).thenReturn(List.of(12));
        when(jobRepository.findActiveJobIdsByWorkspace(recentCheck.getId().toString())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(eligible)).thenReturn(Optional.empty());

        job.execute(Mockito.mock(JobExecutionContext.class));

        verify(dispatchService, times(1)).dispatchDriftCheck(eligible, "serviceAccount");
        verify(dispatchService, never()).dispatchDriftCheck(eq(locked), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(local), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(neverExecuted), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(activeJob), any());
        verify(dispatchService, never()).dispatchDriftCheck(eq(recentCheck), any());
    }

    @Test
    void skipsExecutionAndSchedulesFollowUpWhenActiveCeilingReached() throws Exception {
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobDetail jobDetail = Mockito.mock(JobDetail.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getJobDetail()).thenReturn(jobDetail);
        when(jobDetail.getKey()).thenReturn(new JobKey("TerrakubeV2_WorkspaceDriftEvaluation"));
        when(scheduler.checkExists(any(TriggerKey.class))).thenReturn(false);

        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(5L);

        job.execute(context);

        verify(workspaceRepository, never()).findNightlyDriftCandidates(any());
        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
        verify(scheduler).scheduleJob(any(Trigger.class));
    }

    @Test
    void stopsAtMaxJobsPerRunAndSchedulesFollowUp() throws Exception {
        WorkspaceDriftEvaluationJob capped = new WorkspaceDriftEvaluationJob(
                workspaceRepository, jobRepository, dispatchService, 50, 1, 5, 2, 12);

        Workspace ws1 = eligibleWorkspace("ws-1");
        Workspace ws2 = eligibleWorkspace("ws-2");

        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobDetail jobDetail = Mockito.mock(JobDetail.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getJobDetail()).thenReturn(jobDetail);
        when(jobDetail.getKey()).thenReturn(new JobKey("TerrakubeV2_WorkspaceDriftEvaluation"));
        when(scheduler.checkExists(any(TriggerKey.class))).thenReturn(false);

        when(jobRepository.countByViaAndStatusIn(eq(JobVia.WORKSPACE_DRIFT.getValue()), any())).thenReturn(0L);
        when(workspaceRepository.findNightlyDriftCandidates(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(ws1, ws2)));
        when(jobRepository.findActiveJobIdsByWorkspace(any())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(any())).thenReturn(Optional.empty());

        capped.execute(context);

        verify(dispatchService).dispatchDriftCheck(ws1, "serviceAccount");
        verify(dispatchService, never()).dispatchDriftCheck(eq(ws2), any());
        verify(scheduler).scheduleJob(any(Trigger.class));
    }
}
