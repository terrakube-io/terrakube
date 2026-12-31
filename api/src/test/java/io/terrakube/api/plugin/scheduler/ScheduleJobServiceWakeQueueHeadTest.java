package io.terrakube.api.plugin.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.JobRepository.QueueHead;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;

/** ScheduleJobService.wakeQueueHead: the one place that wakes the front of the FIFO dispatch queue. */
class ScheduleJobServiceWakeQueueHeadTest {

    private final Scheduler scheduler = mock(Scheduler.class);
    private final JobRepository jobRepository = mock(JobRepository.class);
    // One global queue by default so these tests exercise the single-head queries; the per-target
    // queue heads have their own tests below.
    private final ReconciliationProperties reconciliationProperties = globalFifo();
    // Deferral guard off by default so the guarded/unguarded tests exercise the plain queries; the
    // dispatch-retry-aware ladder has its own test.
    private final DispatchRetryProperties dispatchRetryProperties = deferralDisabled();

    private static ReconciliationProperties globalFifo() {
        ReconciliationProperties properties = new ReconciliationProperties();
        properties.setPerTargetFifoEnabled(false);
        return properties;
    }

    private static DispatchRetryProperties deferralDisabled() {
        DispatchRetryProperties properties = new DispatchRetryProperties();
        properties.setAdmissionDeferralEnabled(false);
        return properties;
    }

    private final QueueWakeSignals queueWakeSignals = signals();

    private static QueueWakeSignals signals() {
        QueueWakeSignals signals = mock(QueueWakeSignals.class);
        when(signals.claimWake(anyInt())).thenReturn(true);
        when(signals.unreachable(any())).thenReturn(Set.of());
        return signals;
    }

    private ScheduleJobService subject() {
        return new ScheduleJobService(scheduler, mock(StepRepository.class), jobRepository,
                reconciliationProperties, dispatchRetryProperties, null, queueWakeSignals);
    }

    private static QueueHead head(int jobId, String target) {
        return new QueueHead(jobId, target);
    }

    private Job job(int id) {
        Job job = new Job();
        job.setId(id);
        return job;
    }

    @Test
    void rejectedHookGetsOneRecurringRetryWithoutAnotherImmediateWake() throws SchedulerException {
        var service = subject();
        var rejected = job(77);
        var key = new org.quartz.JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + rejected.getId());
        when(scheduler.checkExists(key)).thenReturn(false, true);
        service.ensureRejectionRetry(rejected);
        service.ensureRejectionRetry(rejected);
        var trigger = ArgumentCaptor.forClass(org.quartz.Trigger.class);
        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), trigger.capture());
        assertThat(trigger.getValue().getJobKey()).isEqualTo(key);
        assertThat(((org.quartz.SimpleTrigger) trigger.getValue()).getRepeatCount()).isEqualTo(-1);
        verify(scheduler, never()).triggerJob(key);
    }

    @Test
    void schedulesImmediatelyWhenThereIsNoTransaction() throws Exception {
        subject().createJobContextAfterCommit(job(42));

        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void refusesToScheduleInsideAnUnsynchronizedTransaction() throws Exception {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> subject().createJobContextAfterCommit(job(42)))
                    .isInstanceOf(IllegalStateException.class);
            verify(scheduler, never()).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void schedulesTheOldestWaitingJob() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(42);
        when(jobRepository.getReferenceById(42)).thenReturn(job(42));

        subject().wakeQueueHead();

        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void doesNothingWhenNoJobIsWaiting() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(null);

        subject().wakeQueueHead();

        verify(scheduler, never()).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void usesTheUnguardedQueryWhenTheAdmissionGuardIsDisabled() throws Exception {
        reconciliationProperties.setAdmissionGuardEnabled(false);
        when(jobRepository.findNextDispatchableJobId()).thenReturn(7);
        when(jobRepository.getReferenceById(7)).thenReturn(job(7));

        subject().wakeQueueHead();

        verify(jobRepository, never()).findNextDispatchableExecutableJobId();
        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void usesTheDeferralAwareQueryWhenDispatchRetryAdmissionDeferralIsEnabled() throws Exception {
        dispatchRetryProperties.setAdmissionDeferralEnabled(true);
        when(jobRepository.findNextDispatchableExecutableNotDeferredJobId()).thenReturn(8);
        when(jobRepository.getReferenceById(8)).thenReturn(job(8));

        subject().wakeQueueHead();

        verify(jobRepository, never()).findNextDispatchableExecutableJobId();
        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void neverThrowsWhenTheDatabaseOrSchedulerFails() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenThrow(new IllegalStateException("db down"));
        assertThatCode(() -> subject().wakeQueueHead()).doesNotThrowAnyException();

        doReturn(9).when(jobRepository).findNextDispatchableExecutableJobId();
        doReturn(job(9)).when(jobRepository).getReferenceById(9);
        when(scheduler.scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class)))
                .thenThrow(new SchedulerException("quartz down"));
        assertThatCode(() -> subject().wakeQueueHead()).doesNotThrowAnyException();
    }

    @Test
    void aHeadWithAPendingWakeIsNotScheduledAgain() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(42);
        when(queueWakeSignals.claimWake(42)).thenReturn(false);

        subject().wakeQueueHead();

        verify(scheduler, never()).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void aWakeThatCannotBeScheduledIsReleased() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(42);
        when(jobRepository.getReferenceById(42)).thenReturn(job(42));
        when(scheduler.scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class)))
                .thenThrow(new SchedulerException("quartz down"));

        subject().wakeQueueHead();

        verify(queueWakeSignals).releaseWake(42);
    }

    @Test
    void theWakeIsMarkedSoItsRunReleasesIt() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(42);
        when(jobRepository.getReferenceById(42)).thenReturn(job(42));
        ArgumentCaptor<org.quartz.JobDetail> detail = ArgumentCaptor.forClass(org.quartz.JobDetail.class);

        subject().wakeQueueHead();

        verify(scheduler).scheduleJob(detail.capture(), any(org.quartz.Trigger.class));
        assertThat(detail.getValue().getJobDataMap()).containsKey(ScheduleJobService.QUEUE_HEAD_WAKE);
        assertThat(detail.getValue().isDurable()).isFalse();
    }

    @Test
    void aStatusChangeRunIsNotAQueueHeadWake() throws Exception {
        ArgumentCaptor<org.quartz.JobDetail> detail = ArgumentCaptor.forClass(org.quartz.JobDetail.class);

        subject().createJobContextNow(job(42));

        verify(scheduler).scheduleJob(detail.capture(), any(org.quartz.Trigger.class));
        assertThat(detail.getValue().getJobDataMap()).doesNotContainKey(ScheduleJobService.QUEUE_HEAD_WAKE);
        verify(queueWakeSignals, never()).claimWake(anyInt());
    }

    @Test
    void aStartedWakeIsReleased() {
        subject().onQueueHeadWakeStarted(42);

        verify(queueWakeSignals).releaseWake(42);
    }

    @Test
    void aDispatchWakesTheGlobalHeadWithoutPerTargetQueues() throws Exception {
        when(jobRepository.findNextDispatchableExecutableJobId()).thenReturn(43);
        when(jobRepository.getReferenceById(43)).thenReturn(job(43));

        subject().onDispatched(42);

        verify(scheduler).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
        verify(jobRepository, never()).findExecutorTarget(anyInt());
    }

    @Test
    void executorRefusalsAreNotTrackedWithoutPerTargetQueues() {
        subject().onExecutorUnavailable(42, true);

        verifyNoInteractions(queueWakeSignals);
        verify(jobRepository, never()).findExecutorTarget(anyInt());
    }

    // --- Per-target FIFO (TK-49) -------------------------------------------------------------

    @Test
    void wakesTheHeadOfEveryExecutorQueue() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(List.of(head(3, "agent:a"), head(11, "default")));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));

        subject().wakeQueueHead();

        verify(scheduler, times(2)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
        verify(jobRepository, never()).findNextDispatchableExecutableJobId();
    }

    @Test
    void oneHeadThatCannotBeScheduledDoesNotStopTheOthers() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(List.of(head(3, "agent:a"), head(11, "default")));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));
        when(scheduler.scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class)))
                .thenThrow(new SchedulerException("quartz hiccup"))
                .thenReturn(null);

        assertThatCode(() -> subject().wakeQueueHead()).doesNotThrowAnyException();

        verify(scheduler, times(2)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void theHeadOfAnUnreachableExecutorWaitsForItsOwnTick() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(List.of(head(3, "agent:down"), head(11, "default")));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));
        when(queueWakeSignals.unreachable(any())).thenReturn(Set.of("agent:down"));

        subject().wakeQueueHead();

        verify(jobRepository, never()).getReferenceById(3);
        verify(jobRepository).getReferenceById(11);
        verify(scheduler, times(1)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void anUnreachableExecutorIsRecordedForItsTarget() {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findExecutorTarget(3)).thenReturn(Optional.of("agent:down"));

        subject().onExecutorUnavailable(3, true);

        verify(queueWakeSignals).markUnreachable("agent:down");
    }

    @Test
    void aFullExecutorStaysWakeable() {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findExecutorTarget(3)).thenReturn(Optional.of("default"));

        subject().onExecutorUnavailable(3, false);

        verifyNoInteractions(queueWakeSignals);
        verify(jobRepository, never()).findExecutorTarget(anyInt());
    }

    @Test
    void aDispatchWakesOnlyTheHeadOfItsOwnQueue() {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findExecutorTarget(2)).thenReturn(Optional.of("agent:a"));
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(List.of(head(3, "agent:a"), head(11, "default")));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));

        subject().onDispatched(2);

        verify(queueWakeSignals).markReachable("agent:a");
        verify(jobRepository).getReferenceById(3);
        verify(jobRepository, never()).getReferenceById(11);
    }

    @Test
    void aDispatchWhoseTargetCannotBeReadWakesEveryQueue() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findExecutorTarget(2)).thenReturn(Optional.empty());
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(List.of(head(3, "agent:a"), head(11, "default")));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));

        subject().onDispatched(2);

        verify(scheduler, times(2)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void wakesAtMostABoundedNumberOfQueueHeadsAndTakesTurns() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        int count = ScheduleJobService.MAX_QUEUE_HEADS_WOKEN + 10;
        List<QueueHead> heads = IntStream.rangeClosed(1, count).mapToObj(id -> head(id, "agent:" + id)).toList();
        when(jobRepository.findPerTargetQueueHeads(true, false)).thenReturn(heads);
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));
        ScheduleJobService service = subject();

        service.wakeQueueHead();
        verify(scheduler, times(ScheduleJobService.MAX_QUEUE_HEADS_WOKEN))
                .scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
        verify(jobRepository, never()).getReferenceById(count);

        // The next wake starts where this one stopped, so the heads past the bound get their turn.
        service.wakeQueueHead();
        verify(jobRepository).getReferenceById(count);
    }

    @Test
    void perTargetHeadsFollowTheAdmissionLadder() {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeads(anyBoolean(), anyBoolean())).thenReturn(List.of());

        reconciliationProperties.setAdmissionGuardEnabled(false);
        subject().wakeQueueHead();
        verify(jobRepository).findPerTargetQueueHeads(false, false);

        reconciliationProperties.setAdmissionGuardEnabled(true);
        dispatchRetryProperties.setAdmissionDeferralEnabled(true);
        subject().wakeQueueHead();
        verify(jobRepository).findPerTargetQueueHeads(true, true);
        verify(jobRepository, never()).findPerTargetQueueHeads(true, false);
    }
}
