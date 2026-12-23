package io.terrakube.api.plugin.scheduler.reconciliation;

import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import java.util.Optional;
import io.terrakube.api.helpers.FailUnkownMethod;
import io.terrakube.api.plugin.scheduler.JobStatusChangeService;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.spool.SpoolRecoveryService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class JobReconciliationSweepTest {

    JobRepository jobRepository;
    StepRepository stepRepository;
    WorkspaceRepository workspaceRepository;
    Scheduler scheduler;
    ScheduleJobService scheduleJobService;
    RedisTemplate<String, Object> redisTemplate;
    ValueOperations<String, Object> valueOperations;
    ReconciliationProperties properties;
    JobReconciliationService reconciliationService;
    JobReconciliationMetrics metrics;
    StorageTypeService storageTypeService;
    SpoolRecoveryService spoolRecoveryService;
    JobStatusChangeService jobStatusChangeService = mock(JobStatusChangeService.class);

    @BeforeEach
    void setup() {
        jobRepository = mock(JobRepository.class, new FailUnkownMethod<JobRepository>());
        stepRepository = mock(StepRepository.class, new FailUnkownMethod<StepRepository>());
        workspaceRepository = mock(WorkspaceRepository.class, new FailUnkownMethod<WorkspaceRepository>());
        scheduler = mock(Scheduler.class, new FailUnkownMethod<Scheduler>());
        scheduleJobService = mock(ScheduleJobService.class, new FailUnkownMethod<ScheduleJobService>());
        redisTemplate = mock(RedisTemplate.class, new FailUnkownMethod<RedisTemplate>());
        valueOperations = mock(ValueOperations.class, new FailUnkownMethod<ValueOperations>());
        reconciliationService = mock(JobReconciliationService.class, new FailUnkownMethod<JobReconciliationService>());
        properties = new ReconciliationProperties();
        metrics = new JobReconciliationMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        storageTypeService = mock(StorageTypeService.class);
        spoolRecoveryService = mock(SpoolRecoveryService.class);
        lenient().doReturn(valueOperations).when(redisTemplate).opsForValue();
        lenient().doAnswer(invocation -> invocation.getArgument(0)).when(workspaceRepository).save(any());
        lenient().doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any());
        lenient().doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(any());
        // Default: jobs have no steps, so the zero-pending reconciliation pass is a no-op unless a
        // test says otherwise (existing trigger/heartbeat tests are unaffected by this feature).
        lenient().doReturn(List.of()).when(stepRepository).findByJobId(anyInt());
        lenient().doReturn(List.of()).when(workspaceRepository).findWithStaleActiveJobStatus(any(), any());
        lenient().doReturn(true).when(valueOperations).setIfAbsent(any(), any(), any(java.time.Duration.class));
        lenient().doReturn(true).when(redisTemplate).delete(anyString());
        lenient().doReturn(1L).when(redisTemplate).execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any(Object[].class));
        // Default to "Redis has been comfortably up for a while" so existing tests aren't
        // affected by the warm-up check; the tests specifically about it override this.
        lenient().doReturn(uptimeProperties(3600)).when(redisTemplate).execute(any(RedisCallback.class));
    }

    private static Properties uptimeProperties(long seconds) {
        Properties properties = new Properties();
        properties.setProperty("uptime_in_seconds", String.valueOf(seconds));
        return properties;
    }

    private JobReconciliationSweep subject() {
        return new JobReconciliationSweep(jobRepository, mock(JobOutcomeMetrics.class), stepRepository, workspaceRepository, scheduler,
                scheduleJobService, redisTemplate, properties, reconciliationService, metrics, jobStatusChangeService, 300L, storageTypeService, spoolRecoveryService);
    }

    private Job job(int id, JobStatus status) {
        Job job = new Job();
        job.setId(id);
        job.setStatus(status);
        job.setUpdatedDate(new Date(System.currentTimeMillis()));
        job.setWorkspace(new Workspace());
        return job;
    }

    private Step step(JobStatus status) {
        Step s = new Step();
        s.setStatus(status);
        return s;
    }

    @Test
    void recreatesTheTriggerForAJobWhoseQuartzContextIsMissing() throws Exception {
        Job pending = job(15, JobStatus.pending);
        doReturn(List.of(pending)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(false).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_15"));
        doNothing().when(scheduleJobService).createJobContext(pending);

        subject().execute(null);

        verify(scheduleJobService, times(1)).createJobContext(pending);
    }

    @Test
    void leavesAJobAloneWhenItsTriggerAlreadyExists() throws Exception {
        Job pending = job(16, JobStatus.pending);
        doReturn(List.of(pending)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_16"));

        subject().execute(null);

        verify(scheduleJobService, times(0)).createJobContext(any());
    }

    @Test
    void swallowsAConcurrentRecreationRaceFromAnotherReplica() throws Exception {
        Job pending = job(17, JobStatus.pending);
        doReturn(List.of(pending)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(false).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_17"));
        doThrow(new ObjectAlreadyExistsException("already exists")).when(scheduleJobService).createJobContext(pending);

        subject().execute(null);

        // No exception propagates - the sweep tick completes normally.
    }

    @Test
    void cancelsOrphanedJobWithNullWorkspaceWithoutFailing() throws Exception {
        Job orphaned = job(18, JobStatus.pending);
        orphaned.setWorkspace(null);
        Step step = step(JobStatus.pending);
        doReturn(List.of(orphaned)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(1).when(jobRepository).updateStatusByIdAndStatusIn(eq(JobStatus.cancelled), eq(18), any());
        doReturn(List.of(step)).when(stepRepository).findByJobId(18);
        doReturn(step).when(stepRepository).save(step);

        subject().execute(null);

        verify(scheduleJobService, times(0)).createJobContext(any());
        // A bulk update, never a save of the entity: it has no workspace, so saving it would write a NULL workspace_id.
        verify(jobRepository, times(1)).updateStatusByIdAndStatusIn(JobStatus.cancelled, 18,
                JobReconciliationSweep.ACTIVE_STATUSES);
        verify(jobRepository, times(0)).save(any());
        assertThat(step.getStatus()).isEqualTo(JobStatus.cancelled);
        verify(stepRepository, times(1)).save(step);
    }

    @Test
    void doesNotJudgeAQueueJobYoungerThanTheGracePeriod() throws Exception {
        Job queued = job(20, JobStatus.queue);
        queued.setUpdatedDate(new Date(System.currentTimeMillis() - 5_000)); // 5s old
        doReturn(List.of(queued)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_20"));

        subject().execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(20), any());
    }

    @Test
    void failsARunningJobPastTheGracePeriodWithNoHeartbeat() throws Exception {
        Job running = job(21, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000)); // 350s old (> 300s grace period)
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_21"));
        doReturn(false).when(redisTemplate).hasKey("executor-job-heartbeat:21");
        doReturn(List.of()).when(stepRepository).findByJobId(21);
        doReturn(1).when(jobRepository).updateStatusByIdAndStatusIn(JobStatus.failed, 21, List.of(JobStatus.queue, JobStatus.running));
        doReturn(true).when(scheduler).deleteJob(new JobKey("TerrakubeV2_Job_21"));

        subject().execute(null);

        verify(jobRepository, times(1)).updateStatusByIdAndStatusIn(JobStatus.failed, 21, List.of(JobStatus.queue, JobStatus.running));
        verify(scheduler, times(1)).deleteJob(new JobKey("TerrakubeV2_Job_21"));
        // The bulk update bypasses Elide's hooks, so the shared service keeps workspace.lastJobStatus in
        // sync, publishes the live status event and sends the notifications.
        org.junit.jupiter.api.Assertions.assertEquals(JobStatus.failed, running.getStatus());
        verify(jobStatusChangeService, times(1)).afterStatusChanged(running);
    }

    private void staleWorkspaces(Workspace... stale) {
        doReturn(List.of()).when(jobRepository).findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(List.of(stale)).when(workspaceRepository).findWithStaleActiveJobStatus(any(), any());
    }

    @Test
    void repairsAWorkspaceThatShowsAnActiveStatusWithoutAnActiveRun() throws Exception {
        Workspace stale = new Workspace();
        stale.setId(java.util.UUID.randomUUID());
        stale.setLastJobStatus(JobStatus.waitingApproval);
        Job newest = job(50, JobStatus.failed);
        Date finishedAt = new Date(System.currentTimeMillis() - 60_000);
        newest.setUpdatedDate(finishedAt);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.of(newest)).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);
        doReturn(1).when(workspaceRepository).repairStaleJobStatus(any(), any(), any(), any(), any());

        subject().execute(null);

        // One conditional update of the two columns, never a save of the workspace read earlier.
        verify(workspaceRepository, times(1)).repairStaleJobStatus(
                eq(stale.getId()), eq(JobStatus.waitingApproval), eq(JobStatus.failed), eq(finishedAt), eq(JobReconciliationSweep.ACTIVE_STATUSES));
        verify(workspaceRepository, never()).save(any());
        // Open pages are told.
        verify(jobStatusChangeService, times(1)).publishStatus(newest);
    }

    @Test
    void aWorkspaceThatChangedWhileItWasBeingRepairedIsLeftAlone() throws Exception {
        Workspace stale = new Workspace();
        stale.setId(java.util.UUID.randomUUID());
        stale.setLastJobStatus(JobStatus.waitingApproval);
        Job newest = job(50, JobStatus.failed);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.of(newest)).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);
        // a run was created in the meantime, so the conditional update matches nothing
        doReturn(0).when(workspaceRepository).repairStaleJobStatus(any(), any(), any(), any(), any());

        subject().execute(null);

        verify(jobStatusChangeService, never()).publishStatus(any());
    }

    @Test
    void aWorkspaceWhoseNewestRunIsActiveAfterAllIsNotTouched() throws Exception {
        Workspace stale = new Workspace();
        stale.setId(java.util.UUID.randomUUID());
        stale.setLastJobStatus(JobStatus.waitingApproval);
        // created after the stale workspaces were listed
        Job created = job(51, JobStatus.pending);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.of(created)).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);

        subject().execute(null);

        verify(workspaceRepository, never()).repairStaleJobStatus(any(), any(), any(), any(), any());
    }

    @Test
    void theDateFallsBackToTheCreationDateOfTheRunWhenItWasNeverUpdated() throws Exception {
        Workspace stale = new Workspace();
        stale.setId(java.util.UUID.randomUUID());
        stale.setLastJobStatus(JobStatus.running);
        Job newest = job(52, JobStatus.completed);
        newest.setUpdatedDate(null);
        Date createdAt = new Date(System.currentTimeMillis() - 3_600_000);
        newest.setCreatedDate(createdAt);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.of(newest)).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);
        doReturn(1).when(workspaceRepository).repairStaleJobStatus(any(), any(), any(), any(), any());

        subject().execute(null);

        verify(workspaceRepository).repairStaleJobStatus(
                eq(stale.getId()), eq(JobStatus.running), eq(JobStatus.completed), eq(createdAt), any());
    }

    @Test
    void repairsAStaleWorkspaceWithNoRunsAtAllToNeverExecutedWithoutADate() throws Exception {
        Workspace stale = new Workspace();
        stale.setId(java.util.UUID.randomUUID());
        stale.setLastJobStatus(JobStatus.running);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.empty()).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);
        doReturn(1).when(workspaceRepository).repairStaleJobStatus(any(), any(), any(), any(), any());

        subject().execute(null);

        verify(workspaceRepository).repairStaleJobStatus(
                eq(stale.getId()), eq(JobStatus.running), eq(JobStatus.NeverExecuted), eq(null), any());
        verify(jobStatusChangeService, never()).publishStatus(any());
    }

    @Test
    void onlyReportsAStaleWorkspaceWhenAutoRemediateIsOff() throws Exception {
        properties.setAutoRemediate(false);
        Workspace stale = new Workspace();
        stale.setLastJobStatus(JobStatus.waitingApproval);
        staleWorkspaces(stale);
        doReturn(java.util.Optional.empty()).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(stale);

        subject().execute(null);

        assertThat(stale.getLastJobStatus()).isEqualTo(JobStatus.waitingApproval);
        verify(workspaceRepository, never()).repairStaleJobStatus(any(), any(), any(), any(), any());
        verify(workspaceRepository, never()).save(any());
    }

    @Test
    void keepsRepairingTheNextWorkspaceWhenOneFails() throws Exception {
        Workspace broken = new Workspace();
        broken.setId(java.util.UUID.randomUUID());
        broken.setLastJobStatus(JobStatus.running);
        Workspace fine = new Workspace();
        fine.setId(java.util.UUID.randomUUID());
        fine.setLastJobStatus(JobStatus.waitingApproval);
        staleWorkspaces(broken, fine);
        doThrow(new RuntimeException("db")).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(broken);
        doReturn(java.util.Optional.empty()).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(fine);
        doReturn(1).when(workspaceRepository).repairStaleJobStatus(any(), any(), any(), any(), any());

        subject().execute(null);

        verify(workspaceRepository).repairStaleJobStatus(
                eq(fine.getId()), eq(JobStatus.waitingApproval), eq(JobStatus.NeverExecuted), eq(null), any());
    }

    @Test
    void leavesARunningJobAloneWhenWithinExtendedGracePeriodWithNoHeartbeat() throws Exception {
        // Issue #3521: a cold-start ephemeral pod reaches ~70-90s before writing its first heartbeat.
        // With the 300s default grace period, the sweep must not fail it.
        Job running = job(21, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 90_000)); // 90s old (< 300s)
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_21"));
        doReturn(false).when(redisTemplate).hasKey("executor-job-heartbeat:21");

        subject().execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(21), any());
    }

    @Test
    void respectsCustomConfiguredHeartbeatGracePeriod() throws Exception {
        JobReconciliationSweep customSweep = new JobReconciliationSweep(
                jobRepository, mock(JobOutcomeMetrics.class), stepRepository, workspaceRepository, scheduler, scheduleJobService, redisTemplate,
                properties, reconciliationService, metrics, jobStatusChangeService, 600L, storageTypeService, spoolRecoveryService);

        Job running = job(30, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 450_000)); // 450s old (< 600s)
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_30"));
        doReturn(false).when(redisTemplate).hasKey("executor-job-heartbeat:30");

        customSweep.execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(30), any());
    }

    @Test
    void leavesARunningJobAloneWhenItsHeartbeatIsStillAlive() throws Exception {
        Job running = job(22, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_22"));
        doReturn(true).when(redisTemplate).hasKey("executor-job-heartbeat:22");

        subject().execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(22), any());
    }

    @Test
    void doesNotFailAJobWhenRedisIsUnreachableDuringTheHeartbeatCheck() throws Exception {
        Job running = job(23, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_23"));
        doThrow(new RedisConnectionFailureException("connection refused"))
                .when(redisTemplate).hasKey("executor-job-heartbeat:23");

        subject().execute(null);

        // A Redis outage must never be treated as "the job is dead" - that would fail every
        // in-flight job on a transient blip, which is far worse than a delayed detection.
        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(23), any());
    }

    @Test
    void doesNotFailAJobWhenRedisWasRecentlyRestarted() throws Exception {
        // This deployment's Redis has no persistent volume - a crash/restart comes back
        // completely empty, so a missing heartbeat right after says nothing about whether the
        // executor is actually still alive. Note hasKey isn't even stubbed here: reaching it
        // would fail this test outright (FailUnkownMethod), proving the warm-up check short-
        // circuits before ever asking Redis about the heartbeat itself.
        Job running = job(25, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_25"));
        doReturn(uptimeProperties(10)).when(redisTemplate).execute(any(RedisCallback.class));

        subject().execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(25), any());
    }

    @Test
    void treatsAnUndeterminableRedisUptimeAsRecentlyRestarted() throws Exception {
        Job running = job(26, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_26"));
        doThrow(new RedisConnectionFailureException("connection refused"))
                .when(redisTemplate).execute(any(RedisCallback.class));

        subject().execute(null);

        verify(jobRepository, times(0)).updateStatusByIdAndStatusIn(eq(JobStatus.failed), eq(26), any());
    }

    @Test
    void doesNotCheckHeartbeatForNonExecutorStatuses() throws Exception {
        Job pending = job(24, JobStatus.pending);
        pending.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(pending)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_24"));

        subject().execute(null);

        verify(redisTemplate, times(0)).hasKey(any());
    }

    @Test
    void reconcilesAZombieApprovedJobBeforeReconcilingItsTrigger() throws Exception {
        Job zombie = job(30, JobStatus.approved);
        doReturn(List.of(zombie)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(List.of(step(JobStatus.completed))).when(stepRepository).findByJobId(30);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_30"));
        doReturn(new ReconciliationResult(30, JobStatus.approved, DerivedOutcome.COMPLETED,
                JobStatus.completed, ReconciliationResult.ReconciliationDisposition.APPLIED, List.of()))
                .when(reconciliationService).reconcile(30, false); // autoRemediate default true

        subject().execute(null);

        verify(reconciliationService, times(1)).reconcile(30, false);
    }

    @Test
    void runsReconcileInDryRunWhenAutoRemediateIsOff() throws Exception {
        properties.setAutoRemediate(false);
        Job zombie = job(31, JobStatus.approved);
        doReturn(List.of(zombie)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(List.of(step(JobStatus.completed))).when(stepRepository).findByJobId(31);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_31"));
        doReturn(new ReconciliationResult(31, JobStatus.approved, DerivedOutcome.COMPLETED,
                JobStatus.completed, ReconciliationResult.ReconciliationDisposition.DRY_RUN, List.of()))
                .when(reconciliationService).reconcile(31, true);

        subject().execute(null);

        verify(reconciliationService, times(1)).reconcile(31, true);
    }

    @Test
    void doesNotReconcileAJobThatStillHasAPendingStep() throws Exception {
        Job working = job(32, JobStatus.approved);
        doReturn(List.of(working)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(List.of(step(JobStatus.pending))).when(stepRepository).findByJobId(32);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_32"));

        subject().execute(null);

        verify(reconciliationService, never()).reconcile(anyInt(), anyBoolean());
    }

    @Test
    void doesNotReconcileWhenSweepDisabled() throws Exception {
        properties.setSweepEnabled(false);
        Job zombie = job(33, JobStatus.approved);
        doReturn(List.of(zombie)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_33"));

        subject().execute(null);

        verify(reconciliationService, never()).reconcile(anyInt(), anyBoolean());
    }

    @Test
    void sweepDoesNotRecreateTriggerAfterReconcilingToTerminal() throws Exception {
        Job zombie = job(40, JobStatus.approved);
        doReturn(List.of(zombie)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(List.of(step(JobStatus.completed))).when(stepRepository).findByJobId(40);
        doReturn(false).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_40"));
        doReturn(new ReconciliationResult(40, JobStatus.approved, DerivedOutcome.COMPLETED,
                JobStatus.completed, ReconciliationResult.ReconciliationDisposition.APPLIED, List.of()))
                .when(reconciliationService).reconcile(40, false);

        subject().execute(null);

        verify(reconciliationService, times(1)).reconcile(40, false);
        verify(scheduleJobService, never()).createJobContext(any());
    }

    @Test
    void sweepDoesNotFlagInFlightJobOnFinalStepAsAnomaly() throws Exception {
        Job running = job(41, JobStatus.running);
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        // Step 1 completed, Step 2 running (in flight)
        doReturn(List.of(step(JobStatus.completed), step(JobStatus.running)))
                .when(stepRepository).findByJobId(41);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_41"));
        doReturn(true).when(redisTemplate).hasKey("executor-job-heartbeat:41");

        subject().execute(null);

        // Active work in progress: must never call reconcile
        verify(reconciliationService, never()).reconcile(anyInt(), anyBoolean());
    }

    @Test
    void sweepDoesNotOverwriteJobWhenItIsNoLongerInExecutorOwnedStatus() throws Exception {
        Job running = job(42, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_42"));
        doReturn(false).when(redisTemplate).hasKey("executor-job-heartbeat:42");
        // Simulated race: by the time heartbeat check executes, job was completed in DB (rows updated = 0)
        doReturn(0).when(jobRepository).updateStatusByIdAndStatusIn(
                JobStatus.failed, 42, List.of(JobStatus.queue, JobStatus.running));

        subject().execute(null);

        verify(jobRepository, times(1)).updateStatusByIdAndStatusIn(
                JobStatus.failed, 42, List.of(JobStatus.queue, JobStatus.running));
        verify(stepRepository, never()).save(any());
        verify(workspaceRepository, never()).save(any());
        verify(scheduler, never()).deleteJob(any());
    }

    @Test
    void sweepProbesStorageAndRecoversSpooledOutputWhenExecutorHeartbeatExpires() throws Exception {
        io.terrakube.api.plugin.storage.StorageTypeService storageTypeService = mock(io.terrakube.api.plugin.storage.StorageTypeService.class);
        io.terrakube.api.plugin.scheduler.spool.SpoolRecoveryService spoolRecoveryService = mock(io.terrakube.api.plugin.scheduler.spool.SpoolRecoveryService.class);

        Job running = job(43, JobStatus.running);
        running.setUpdatedDate(new Date(System.currentTimeMillis() - 350_000));
        io.terrakube.api.rs.Organization org = new io.terrakube.api.rs.Organization();
        org.setId(UUID.randomUUID());
        running.setOrganization(org);

        UUID stepId = UUID.randomUUID();
        Step step = new Step();
        step.setId(stepId);
        step.setStatus(JobStatus.running);
        step.setJob(running);

        doReturn(List.of(running)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_43"));
        doReturn(false).when(redisTemplate).hasKey("executor-job-heartbeat:43");
        doReturn(List.of(step)).when(stepRepository).findByJobId(43);
        doReturn(step).when(stepRepository).save(any(Step.class));
        doReturn(1).when(stepRepository).acquireLease(eq(stepId), anyString(), any(Date.class), any(Date.class));
        doReturn(1).when(jobRepository).updateStatusByIdAndStatusIn(
                JobStatus.failed, 43, List.of(JobStatus.queue, JobStatus.running));
        doReturn(true).when(scheduler).deleteJob(any(JobKey.class));

        doReturn(true).when(storageTypeService).hasSpooledContextPatch(org.getId().toString(), "43", stepId.toString(), "plan");
        doReturn(false).when(storageTypeService).hasSpooledContextPatch(org.getId().toString(), "43", stepId.toString(), "apply");
        doReturn(true).when(spoolRecoveryService).recoverStep(any(Step.class));

        JobReconciliationSweep sweepWithSpool = new JobReconciliationSweep(
                jobRepository, mock(JobOutcomeMetrics.class), stepRepository, workspaceRepository, scheduler,
                scheduleJobService, redisTemplate, properties, reconciliationService, metrics,
                jobStatusChangeService, 300L, storageTypeService, spoolRecoveryService);

        sweepWithSpool.execute(null);

        verify(storageTypeService).hasSpooledContextPatch(org.getId().toString(), "43", stepId.toString(), "plan");
        verify(stepRepository).acquireLease(eq(stepId), anyString(), any(Date.class), any(Date.class));
        verify(spoolRecoveryService).recoverStep(step);
        verify(jobRepository).updateStatusByIdAndStatusIn(JobStatus.failed, 43, List.of(JobStatus.queue, JobStatus.running));
    }

    @Test
    void zeroPendingJob_DoesNotProbeStorage_WhenExecutorAlive() throws Exception {
        io.terrakube.api.plugin.storage.StorageTypeService storageTypeService = mock(io.terrakube.api.plugin.storage.StorageTypeService.class);
        io.terrakube.api.plugin.scheduler.spool.SpoolRecoveryService spoolRecoveryService = mock(io.terrakube.api.plugin.scheduler.spool.SpoolRecoveryService.class);

        Job stuck = job(55, JobStatus.running);
        io.terrakube.api.rs.Organization org = new io.terrakube.api.rs.Organization();
        org.setId(UUID.randomUUID());
        stuck.setOrganization(org);

        UUID stepId = UUID.randomUUID();
        Step completedStep = new Step();
        completedStep.setId(stepId);
        completedStep.setStatus(JobStatus.completed);
        completedStep.setJob(stuck);

        doReturn(List.of(stuck)).when(jobRepository)
                .findAllByStatusInOrderByIdAsc(JobReconciliationSweep.ACTIVE_STATUSES);
        doReturn(true).when(scheduler).checkExists(new JobKey("TerrakubeV2_Job_55"));
        doReturn(true).when(redisTemplate).hasKey("executor-job-heartbeat:55");
        doReturn(List.of(completedStep)).when(stepRepository).findByJobId(55);

        ReconciliationResult reconResult = new ReconciliationResult(55, JobStatus.running, DerivedOutcome.COMPLETED,
                JobStatus.completed, ReconciliationResult.ReconciliationDisposition.APPLIED, List.of());
        doReturn(reconResult).when(reconciliationService).reconcile(eq(55), anyBoolean());

        JobReconciliationSweep sweepWithSpool = new JobReconciliationSweep(
                jobRepository, mock(JobOutcomeMetrics.class), stepRepository, workspaceRepository, scheduler,
                scheduleJobService, redisTemplate, properties, reconciliationService, metrics,
                jobStatusChangeService, 300L, storageTypeService, spoolRecoveryService);

        sweepWithSpool.execute(null);

        verify(storageTypeService, never()).hasSpooledContextPatch(anyString(), anyString(), anyString(), anyString());
        verify(spoolRecoveryService, never()).recoverStep(any(Step.class));
        verify(reconciliationService).reconcile(eq(55), anyBoolean());
    }

    @Test
    void clusterInfoWarmupCheck_ReturnsFalseWhenAllNodesWarmedUp() {
        Properties clusterInfo = new Properties();
        clusterInfo.setProperty("10.0.0.1:6379.uptime_in_seconds", "3600");
        clusterInfo.setProperty("10.0.0.2:6379.uptime_in_seconds", "1200");

        org.assertj.core.api.Assertions.assertThat(JobReconciliationSweep.isRedisWithinWarmupPeriod(clusterInfo)).isFalse();
    }

    @Test
    void clusterInfoWarmupCheck_ReturnsTrueWhenAnyNodeRecentlyRestarted() {
        Properties clusterInfo = new Properties();
        clusterInfo.setProperty("10.0.0.1:6379.uptime_in_seconds", "3600");
        clusterInfo.setProperty("10.0.0.2:6379.uptime_in_seconds", "45");

        org.assertj.core.api.Assertions.assertThat(JobReconciliationSweep.isRedisWithinWarmupPeriod(clusterInfo)).isTrue();
    }

    @Test
    void clusterInfoWarmupCheck_ReturnsTrueWhenUptimeMissing() {
        org.assertj.core.api.Assertions.assertThat(JobReconciliationSweep.isRedisWithinWarmupPeriod(new Properties())).isTrue();
        org.assertj.core.api.Assertions.assertThat(JobReconciliationSweep.isRedisWithinWarmupPeriod(null)).isTrue();
    }
}
