package io.terrakube.api.plugin.scheduler.drift;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.terrakube.api.plugin.notification.DriftNotificationService;
import io.terrakube.api.plugin.notification.payload.DriftNotificationSummary;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;

class DriftCheckServiceTest {

    // The flow a run stored when it started: its steps as the template wrote them, base64 encoded.
    private static String flow(String... types) {
        StringBuilder yaml = new StringBuilder("flow:\n");
        int step = 100;
        for (String type : types) {
            yaml.append("  - type: ").append(type).append("\n    step: ").append(step).append("\n");
            step += 100;
        }
        return java.util.Base64.getEncoder().encodeToString(yaml.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private JobRepository jobRepository;
    private WorkspaceRepository workspaceRepository;
    private DriftCheckService service;
    private Workspace workspace;

    @BeforeEach
    void setUp() {
        jobRepository = mock(JobRepository.class);
        when(jobRepository.markDriftResultIfUnset(any(Integer.class), any())).thenReturn(1);
        workspaceRepository = mock(WorkspaceRepository.class);
        service = new DriftCheckService(jobRepository, workspaceRepository);
        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("ledger-db");
    }

    private Job check(int id, int add, int change, int destroy) {
        Job job = new Job();
        job.setId(id);
        job.setVia(JobVia.SCHEDULE.getValue());
        job.setTcl(flow("terraformPlan"));
        job.setStatus(JobStatus.completed);
        job.setWorkspace(workspace);
        job.setPlanAdd(add);
        job.setPlanChange(change);
        job.setPlanDestroy(destroy);
        job.setCreatedDate(new Date(1_000_000L * id));
        when(jobRepository.findById(id)).thenReturn(Optional.of(job));
        return job;
    }

    @Test
    void aScheduledPlanOnlyRunWithChangesMarksTheWorkspaceDrifted() {
        Job job = check(7, 0, 2, 0);

        service.record(7);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), eq(job.getCreatedDate()), any(Date.class), eq(7), eq(0), eq(2), eq(0));
        verify(jobRepository).markDriftResultIfUnset(7, "drift");
    }

    @Test
    void theLoadedEntitiesAreLeftUntouchedSoTheCommitCannotWriteWholeRowsBack() {
        Job job = check(7, 0, 2, 0);

        service.record(7);

        assertThat(job.getDriftResult()).isNull();
        assertThat(workspace.getDriftStatus()).isNull();
        assertThat(workspace.getDriftFirstSeen()).isNull();
        assertThat(workspace.getDriftJobId()).isNull();
    }

    @Test
    void driftKeepsTheDateItWasFirstSeenWhileItContinues() {
        Date firstSeen = new Date(5_000L);
        workspace.setDriftStatus("drifted");
        workspace.setDriftFirstSeen(firstSeen);
        check(9, 0, 2, 0);

        service.record(9);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), eq(firstSeen), any(Date.class), eq(9), eq(0), eq(2), eq(0));
    }

    @Test
    void aCheckWithNoChangesMakesItCleanAndForgetsWhenDriftStarted() {
        workspace.setDriftStatus("drifted");
        workspace.setDriftFirstSeen(new Date(5_000L));
        check(9, 0, 0, 0);

        service.record(9);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("clean"), isNull(), any(Date.class), eq(9), eq(0), eq(0), eq(0));
        verify(jobRepository).markDriftResultIfUnset(9, "clean");
    }

    @Test
    void aNewDriftAfterACleanCheckStartsAgain() {
        workspace.setDriftStatus("clean");
        Job again = check(11, 1, 0, 0);

        service.record(11);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), eq(again.getCreatedDate()), any(Date.class), eq(11), eq(1), eq(0), eq(0));
    }

    @Test
    void aRefreshOnlyPlanIsNotACheck() {
        Job job = check(7, 0, 0, 0);
        job.setRefreshOnly(true);

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
        verify(jobRepository, never()).markDriftResultIfUnset(any(Integer.class), any());
    }

    @Test
    void aCheckThatANewerOneHasOvertakenIsIgnoredWithoutFailing() {
        check(7, 0, 1, 0);
        when(workspaceRepository.updateDrift(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        service.record(7);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), any(Date.class), any(Date.class), eq(7), eq(0), eq(1), eq(0));
    }

    @Test
    void aRunThatIsNotScheduledIsNotACheck() {
        Job job = check(7, 0, 2, 0);
        job.setVia(JobVia.UI.getValue());

        service.record(7);

        assertThat(job.getDriftResult()).isNull();
        assertThat(workspace.getDriftStatus()).isNull();
        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aScheduledRunThatCanApplyIsNotACheck() {
        Job job = check(7, 0, 2, 0);
        job.setTcl(flow("terraformPlan", "terraformApply"));

        service.record(7);

        assertThat(job.getDriftResult()).isNull();
        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aScheduledPlanOfADestroyIsNotACheckBecauseEveryResourceIsADelete() {
        check(7, 0, 0, 12);
        jobRepository.findById(7).get().setTcl(flow("terraformPlanDestroy"));
        workspace.setDriftStatus("clean");

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
        verify(jobRepository, never()).markDriftResultIfUnset(any(Integer.class), any());
    }

    @Test
    void aPlanFollowedByAPlanOfADestroyIsNotACheckEither() {
        check(7, 0, 0, 12);
        jobRepository.findById(7).get().setTcl(flow("terraformPlan", "terraformPlanDestroy"));

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRunThatFailedSaysNothingEvenWithPlanCountsFromAStreamThatWasCutShort() {
        Job job = check(7, 0, 0, 0);
        job.setStatus(JobStatus.failed);
        workspace.setDriftStatus("drifted");

        service.record(7);

        assertThat(workspace.getDriftStatus()).isEqualTo("drifted");
        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void completedAutoRemediationClearsDriftedStatusToClean() {
        workspace.setDriftStatus("drifted");
        Job remediate = check(30, 0, 0, 0);
        remediate.setVia(JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        remediate.setTcl(flow("terraformPlan", "terraformApply"));
        when(workspaceRepository.updateDrift(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        service.record(30);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("clean"), isNull(), any(Date.class),
                eq(30), eq(0), eq(0), eq(0));
    }

    @Test
    void aRunWithNoChangesIsASuccessfulCheckToo() {
        Job job = check(7, 0, 0, 0);
        job.setStatus(JobStatus.noChanges);

        service.record(7);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("clean"), isNull(), any(Date.class), eq(7), eq(0), eq(0), eq(0));
    }

    @Test
    void aRunWhoseResultIsAlreadyRecordedIsNotRecordedAgain() {
        Job job = check(7, 0, 2, 0);
        job.setDriftResult("drift");

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRunWithoutAStoredFlowIsNotACheck() {
        Job job = check(7, 0, 2, 0);
        job.setTcl(null);

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRunWithoutPlanCountsLeavesTheWorkspaceAsItWas() {
        Job job = check(7, 0, 0, 0);
        job.setPlanAdd(null);
        workspace.setDriftStatus("drifted");

        service.record(7);

        assertThat(workspace.getDriftStatus()).isEqualTo("drifted");
        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aMissingJobOrWorkspaceDoesNothing() {
        service.record(404);
        Job orphan = check(7, 0, 2, 0);
        orphan.setWorkspace(null);

        service.record(7);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aWorkspaceDriftRunWithChangesMarksTheWorkspaceDriftedWithCounts() {
        Job job = check(12, 1, 2, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());

        service.record(12);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), eq(job.getCreatedDate()), any(Date.class), eq(12), eq(1), eq(2), eq(0));
        verify(jobRepository).markDriftResultIfUnset(12, "drift");
    }

    @Test
    void aWorkspaceDriftRunWithoutPlanCountsFallsBackToPlanChanges() {
        Job driftedJob = check(13, 0, 0, 0);
        driftedJob.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        driftedJob.setPlanAdd(null);
        driftedJob.setPlanChanges(true);

        service.record(13);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("drifted"), eq(driftedJob.getCreatedDate()), any(Date.class), eq(13), isNull(), isNull(), isNull());
        verify(jobRepository).markDriftResultIfUnset(13, "drift");

        Job cleanJob = check(14, 0, 0, 0);
        cleanJob.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        cleanJob.setPlanAdd(null);
        cleanJob.setPlanChanges(false);

        service.record(14);

        verify(workspaceRepository).updateDrift(eq(workspace.getId()), eq("clean"), isNull(), any(Date.class), eq(14), isNull(), isNull(), isNull());
        verify(jobRepository).markDriftResultIfUnset(14, "clean");
    }

    @Test
    void aFailedWorkspaceDriftRunRecordsFailureForAutoPause() {
        Job job = check(15, 0, 0, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        job.setStatus(JobStatus.failed);
        when(jobRepository.markDriftResultIfUnset(15, "failed")).thenReturn(1);
        when(workspaceRepository.recordDriftCheckFailure(workspace.getId(), 5, 15)).thenReturn(1);

        service.recordFailure(15);

        verify(jobRepository).markDriftResultIfUnset(15, "failed");
        verify(workspaceRepository).recordDriftCheckFailure(workspace.getId(), 5, 15);
    }

    @Test
    void aRepeatedFailureCallForTheSameJobIsCountedOnce() {
        Job job = check(15, 0, 0, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        job.setStatus(JobStatus.failed);
        when(jobRepository.markDriftResultIfUnset(15, "failed")).thenReturn(1).thenReturn(0);
        when(workspaceRepository.recordDriftCheckFailure(workspace.getId(), 5, 15)).thenReturn(1);

        service.recordFailure(15);
        job.setDriftResult("failed");
        service.recordFailure(15);

        verify(workspaceRepository).recordDriftCheckFailure(workspace.getId(), 5, 15);
    }

    @Test
    void aFailedRemediationApplyOrRefreshOnlyWorkspaceDriftRunDoesNotCountAsFailure() {
        Job applyJob = check(18, 0, 0, 0);
        applyJob.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        applyJob.setStatus(JobStatus.failed);
        applyJob.setTcl(flow("terraformPlan", "terraformApply"));

        service.recordFailure(18);

        Job refreshJob = check(19, 0, 0, 0);
        refreshJob.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        refreshJob.setStatus(JobStatus.failed);
        refreshJob.setRefreshOnly(true);

        service.recordFailure(19);

        verify(jobRepository, never()).markDriftResultIfUnset(any(Integer.class), any());
        verify(workspaceRepository, never()).recordDriftCheckFailure(any(), any(Integer.class), any(Integer.class));
    }

    @Test
    void spoolRecoveryPlanCountsBackfillAFallbackWorkspaceDriftCheck() {
        workspace.setDriftStatus("drifted");
        workspace.setDriftJobId(20);
        workspace.setDriftAdd(null);

        Job job = check(20, 1, 2, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        job.setDriftResult("drift");

        service.record(20);

        verify(workspaceRepository).backfillDriftCounts(workspace.getId(), 20, 1, 2, 0);
        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void concurrentRecordThatLosesAtomicClaimDoesNotUpdateWorkspace() {
        check(21, 0, 0, 0);
        when(jobRepository.markDriftResultIfUnset(21, "clean")).thenReturn(0);

        service.record(21);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
        verify(workspaceRepository, never()).backfillDriftCounts(any(), any(), any(), any(), any());
    }

    @Test
    void concurrentRecordThatLosesAtomicClaimWithWorkspaceDriftCountsBackfillsWorkspace() {
        Job job = check(22, 1, 2, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        when(jobRepository.markDriftResultIfUnset(22, "drift")).thenReturn(0);

        service.record(22);

        verify(workspaceRepository, never()).updateDrift(any(), any(), any(), any(), any(), any(), any(), any());
        verify(workspaceRepository).backfillDriftCounts(workspace.getId(), 22, 1, 2, 0);
    }

    @Test
    void aFailedScheduleRunDoesNotRecordAutoPauseFailure() {
        Job job = check(16, 0, 0, 0);
        job.setVia(JobVia.SCHEDULE.getValue());
        job.setStatus(JobStatus.failed);

        service.recordFailure(16);

        verify(workspaceRepository, never()).recordDriftCheckFailure(any(), any(Integer.class), any(Integer.class));
    }

    @Test
    void aDriftedWorkspaceDriftRunTriggersAutoRemediationWhenEnabled() {
        WorkspaceDriftDispatchService dispatchService = mock(WorkspaceDriftDispatchService.class);
        DriftCheckService serviceWithRemediation = new DriftCheckService(
                jobRepository, workspaceRepository, 5, dispatchService);

        workspace.setDriftAutoRemediate(true);
        Job job = check(17, 0, 1, 0);
        job.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        when(workspaceRepository.updateDrift(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        serviceWithRemediation.record(17);

        verify(dispatchService).dispatchAutoRemediateIfEligible(workspace, 17);
    }

    @Test
    void driftNotificationFiresOnTransitionAndCountChangesOnly() {
        DriftNotificationService notificationService = mock(DriftNotificationService.class);
        DriftCheckService serviceWithNotifs = new DriftCheckService(
                jobRepository, workspaceRepository, 5, null, notificationService);
        when(workspaceRepository.updateDrift(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        // 1. clean (0/0/0) -> drifted (1/0/0): notifies strictly via state transition
        workspace.setDriftStatus("clean");
        workspace.setDriftAdd(0);
        workspace.setDriftChange(0);
        workspace.setDriftDestroy(0);
        Job firstDrift = check(18, 1, 0, 0);
        serviceWithNotifs.record(18);
        verify(workspaceRepository).lockForUpdate(workspace.getId());
        verify(notificationService).notifyDriftDetected(eq(firstDrift), eq(workspace), any(DriftNotificationSummary.class));

        // 2. already drifted with identical counts: does NOT notify again
        workspace.setDriftStatus("drifted");
        workspace.setDriftFirstSeen(firstDrift.getCreatedDate());
        workspace.setDriftAdd(5);
        workspace.setDriftChange(0);
        workspace.setDriftDestroy(0);
        Job sameDrift = check(19, 5, 0, 0);
        serviceWithNotifs.record(19);
        verify(notificationService, never()).notifyDriftDetected(eq(sameDrift), any(), any());

        // 3. partial remediation (~5 -> ~3): does NOT re-notify
        Job partialRemediation = check(20, 3, 0, 0);
        serviceWithNotifs.record(20);
        verify(notificationService, never()).notifyDriftDetected(eq(partialRemediation), any(), any());

        // 4. already drifted and null-count fallback arrives: does NOT re-notify
        Job nullCountsAlreadyDrifted = check(21, 0, 0, 0);
        nullCountsAlreadyDrifted.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        nullCountsAlreadyDrifted.setPlanAdd(null);
        nullCountsAlreadyDrifted.setPlanChanges(true);
        serviceWithNotifs.record(21);
        verify(notificationService, never()).notifyDriftDetected(eq(nullCountsAlreadyDrifted), any(), any());

        // 5. already drifted and counts increase (5 -> 6): notifies again
        Job increasedDrift = check(22, 6, 1, 0);
        serviceWithNotifs.record(22);
        verify(notificationService).notifyDriftDetected(eq(increasedDrift), eq(workspace), any(DriftNotificationSummary.class));

        // 6. clean -> drifted via no-counts fallback: notifies
        workspace.setDriftStatus("clean");
        workspace.setDriftFirstSeen(null);
        Job fallbackTransition = check(23, 0, 0, 0);
        fallbackTransition.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        fallbackTransition.setPlanAdd(null);
        fallbackTransition.setPlanChanges(true);
        serviceWithNotifs.record(23);
        verify(notificationService).notifyDriftDetected(eq(fallbackTransition), eq(workspace), any(DriftNotificationSummary.class));

        // 7. drifted -> clean: does NOT notify
        workspace.setDriftStatus("drifted");
        Job backToClean = check(24, 0, 0, 0);
        serviceWithNotifs.record(24);
        verify(notificationService, never()).notifyDriftDetected(eq(backToClean), any(), any());

        // 8. stale updateDrift == 0: does NOT notify
        workspace.setDriftStatus("clean");
        when(workspaceRepository.updateDrift(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);
        Job stale = check(25, 1, 0, 0);
        serviceWithNotifs.record(25);
        verify(notificationService, never()).notifyDriftDetected(eq(stale), any(), any());

        // 9. backfill on WORKSPACE_DRIFT never notifies again
        workspace.setDriftJobId(26);
        workspace.setDriftAdd(null);
        Job backfill = check(26, 1, 2, 0);
        backfill.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        backfill.setDriftResult("drift");
        serviceWithNotifs.record(26);
        verify(notificationService, never()).notifyDriftDetected(eq(backfill), any(), any());
    }
}
