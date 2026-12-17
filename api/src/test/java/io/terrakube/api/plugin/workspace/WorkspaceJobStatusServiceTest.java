package io.terrakube.api.plugin.workspace;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkspaceJobStatusServiceTest {

    @Mock
    JobRepository jobRepository;
    @Mock
    WorkspaceRepository workspaceRepository;

    WorkspaceJobStatusService service;
    Workspace workspace;

    @BeforeEach
    void setUp() {
        service = new WorkspaceJobStatusService(jobRepository, workspaceRepository);
        workspace = new Workspace();
    }

    private Job job(int id, JobStatus status) {
        Job job = new Job();
        job.setId(id);
        job.setStatus(status);
        job.setWorkspace(workspace);
        return job;
    }

    private static final String PLAN = Base64.getEncoder().encodeToString(
            "flow:\n- type: terraformPlan\n  step: 100\n".getBytes(StandardCharsets.UTF_8));
    private static final String APPLY = Base64.getEncoder().encodeToString(
            "flow:\n- type: terraformPlan\n  step: 100\n- type: terraformApply\n  step: 200\n".getBytes(StandardCharsets.UTF_8));

    private Job job(int id, JobStatus status, String tcl) {
        Job job = job(id, status);
        job.setTcl(tcl);
        return job;
    }

    private void nothingUnfinished() {
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());
    }

    private void runsBelow(int id, List<Job> runs) {
        when(jobRepository.findByWorkspaceAndIdLessThanOrderByIdDesc(eq(workspace), eq(id), any())).thenReturn(runs);
    }

    private void olderActiveJob(Job other, Job changed) {
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(eq(workspace), eq(changed.getId()), any()))
                .thenReturn(Optional.of(other));
    }

    @Test
    void aNewPendingRunBehindARunWaitingForApprovalKeepsTheWaitingStatus() {
        Job waiting = job(1, JobStatus.waitingApproval);
        Job created = job(2, JobStatus.pending);
        olderActiveJob(waiting, created);

        assertEquals(JobStatus.waitingApproval, service.statusFor(created));
    }

    @Test
    void theOldestUnfinishedRunDecidesNotTheOneThatChangedLast() {
        Job running = job(1, JobStatus.running);
        Job queued = job(2, JobStatus.queue);
        olderActiveJob(running, queued);

        assertEquals(JobStatus.running, service.statusFor(queued));
    }

    @Test
    void theOldestUnfinishedRunShowsItsOwnNewStatusWhenItIsTheOneThatChanged() {
        Job waiting = job(1, JobStatus.approved);
        Job newer = job(2, JobStatus.pending);
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(eq(workspace), eq(1), any()))
                .thenReturn(Optional.of(newer));

        assertEquals(JobStatus.approved, service.statusFor(waiting));
    }

    @Test
    void aFinishedRunShowsTheStatusOfTheRunThatNowHoldsTheQueue() {
        Job finished = job(1, JobStatus.completed);
        Job next = job(2, JobStatus.pending);
        olderActiveJob(next, finished);

        assertEquals(JobStatus.pending, service.statusFor(finished));
    }

    @Test
    void whenNothingElseIsUnfinishedTheChangedRunDecides() {
        Job failed = job(3, JobStatus.failed);
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());

        assertEquals(JobStatus.failed, service.statusFor(failed));
    }

    @Test
    void anUpdateOfAnOlderFinishedRunDoesNotBringBackItsStatus() {
        Job oldFailed = job(1, JobStatus.failed);
        Job latestCompleted = job(2, JobStatus.completed);
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(latestCompleted));

        assertEquals(JobStatus.completed, service.statusFor(oldFailed));
    }

    @Test
    void theLatestFinishedRunDecidesWhenItIsTheOneThatChanged() {
        Job latest = job(2, JobStatus.failed);
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());
        // the row in the database can still hold the status from before this change
        Job stored = job(2, JobStatus.running);
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(stored));

        assertEquals(JobStatus.failed, service.statusFor(latest));
    }

    @Test
    void theDateOfARunWaitingBehindNothingNewIsTheDateOfTheRunThatHoldsTheQueue() {
        Job waiting = job(1, JobStatus.waitingApproval);
        Date monday = new Date(1_000_000_000L);
        waiting.setUpdatedDate(monday);
        Job created = job(2, JobStatus.pending);
        olderActiveJob(waiting, created);

        WorkspaceJobStatusService.Shown shown = service.shownFor(created);

        assertEquals(JobStatus.waitingApproval, shown.status());
        assertEquals(monday, shown.date());
    }

    @Test
    void theDateIsNowWhenTheRunThatChangedIsTheOneShown() {
        Job running = job(1, JobStatus.running);
        running.setUpdatedDate(new Date(1_000_000_000L));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());
        long before = System.currentTimeMillis();

        WorkspaceJobStatusService.Shown shown = service.shownFor(running);

        assertTrue(shown.date().getTime() >= before);
    }

    @Test
    void aRunWithoutAnUpdatedDateFallsBackToNow() {
        Job waiting = job(1, JobStatus.waitingApproval);
        Job created = job(2, JobStatus.pending);
        olderActiveJob(waiting, created);

        assertNotNull(service.shownFor(created).date());
    }

    @Test
    void refreshSavesTheStatusAndTheDateOnTheWorkspace() {
        Job waiting = job(1, JobStatus.waitingApproval);
        Job created = job(2, JobStatus.pending);
        olderActiveJob(waiting, created);

        service.refresh(created);

        assertEquals(JobStatus.waitingApproval, workspace.getLastJobStatus());
        assertNotNull(workspace.getLastJobDate());
        verify(workspaceRepository).updateLastJobStatus(isNull(), eq(JobStatus.waitingApproval), any(Date.class));
    }

    @Test
    void lookingAgainAtARunWhoseStatusIsAlreadyShownKeepsTheDate() {
        Job waiting = job(1, JobStatus.waitingApproval);
        waiting.setCreatedDate(new Date(1_000_000_000L));
        Date shownSince = new Date(1_000_500_000L);
        workspace.setLastJobStatus(JobStatus.waitingApproval);
        workspace.setLastJobDate(shownSince);
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());

        service.refresh(waiting);

        assertEquals(shownSince, workspace.getLastJobDate());
        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
    }

    @Test
    void aStatusThatChangesMovesTheDateToNow() {
        Job approved = job(1, JobStatus.approved);
        approved.setCreatedDate(new Date(1_000_000_000L));
        workspace.setLastJobStatus(JobStatus.waitingApproval);
        workspace.setLastJobDate(new Date(1_000_500_000L));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());
        long before = System.currentTimeMillis();

        service.refresh(approved);

        assertTrue(workspace.getLastJobDate().getTime() >= before);
        verify(workspaceRepository).updateLastJobStatus(isNull(), eq(JobStatus.approved), any(Date.class));
    }

    @Test
    void aNewerRunWithTheSameStatusMovesTheDate() {
        Job waiting = job(2, JobStatus.waitingApproval);
        waiting.setCreatedDate(new Date(2_000_000_000L));
        workspace.setLastJobStatus(JobStatus.waitingApproval);
        workspace.setLastJobDate(new Date(1_000_000_000L));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any()))
                .thenReturn(Optional.empty());

        service.refresh(waiting);

        assertTrue(workspace.getLastJobDate().getTime() > 2_000_000_000L);
        verify(workspaceRepository).updateLastJobStatus(isNull(), eq(JobStatus.waitingApproval), any(Date.class));
    }

    @Test
    void aFailedPlanDoesNotHideTheStatusOfTheLastApply() {
        Date monday = new Date(1_000_000_000L);
        Job apply = job(1, JobStatus.completed, APPLY);
        apply.setUpdatedDate(monday);
        Job plan = job(2, JobStatus.failed, PLAN);
        nothingUnfinished();
        // the row in the database can still hold the status from before this change
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(job(2, JobStatus.running, PLAN)));
        runsBelow(2, List.of(apply));

        WorkspaceJobStatusService.Shown shown = service.shownFor(plan);

        assertEquals(JobStatus.completed, shown.status());
        assertEquals(monday, shown.date());
    }

    @Test
    void aGoodPlanDoesNotHideAFailedApply() {
        Job apply = job(1, JobStatus.failed, APPLY);
        Job plan = job(2, JobStatus.completed, PLAN);
        nothingUnfinished();
        runsBelow(2, List.of(apply));

        assertEquals(JobStatus.failed, service.statusFor(plan));
    }

    @Test
    void aWorkspaceThatOnlyRanPlansShowsItsLatestPlan() {
        Job plan = job(2, JobStatus.failed, PLAN);
        nothingUnfinished();
        runsBelow(2, List.of(job(1, JobStatus.completed, PLAN)));

        assertEquals(JobStatus.failed, service.statusFor(plan));
    }

    @Test
    void theLastApplyIsFoundBehindAFullPageOfPlans() {
        Job plan = job(30, JobStatus.failed, PLAN);
        nothingUnfinished();
        List<Job> plans = new ArrayList<>();
        for (int id = 29; id >= 10; id--) {
            plans.add(job(id, JobStatus.completed, PLAN));
        }
        runsBelow(30, plans);
        runsBelow(10, List.of(job(9, JobStatus.completed, APPLY)));

        assertEquals(JobStatus.completed, service.statusFor(plan));
    }

    @Test
    void aRunThatNeverStartedStillDecides() {
        Job cancelled = job(2, JobStatus.cancelled);
        nothingUnfinished();

        assertEquals(JobStatus.cancelled, service.statusFor(cancelled));
        verify(jobRepository, never()).findByWorkspaceAndIdLessThanOrderByIdDesc(any(), anyInt(), any());
    }

    @Test
    void aJobWithoutWorkspaceChangesNothing() {
        Job orphan = new Job();
        orphan.setId(9);
        orphan.setStatus(JobStatus.running);

        service.refresh(orphan);

        assertEquals(JobStatus.running, service.statusFor(orphan));
        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
    }
}
