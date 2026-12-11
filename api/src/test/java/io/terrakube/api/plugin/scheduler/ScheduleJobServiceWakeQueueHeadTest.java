package io.terrakube.api.plugin.scheduler;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.repository.JobRepository;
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

    private ScheduleJobService subject() {
        return new ScheduleJobService(scheduler, mock(StepRepository.class), jobRepository,
                reconciliationProperties, dispatchRetryProperties, null);
    }

    private Job job(int id) {
        Job job = new Job();
        job.setId(id);
        return job;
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

    // --- Per-target FIFO (TK-49) -------------------------------------------------------------

    @Test
    void wakesTheHeadOfEveryExecutorQueue() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeadExecutableJobIds()).thenReturn(List.of(3, 11));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));

        subject().wakeQueueHead();

        verify(scheduler, times(2)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
        verify(jobRepository, never()).findNextDispatchableExecutableJobId();
    }

    @Test
    void oneHeadThatCannotBeScheduledDoesNotStopTheOthers() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeadExecutableJobIds()).thenReturn(List.of(3, 11));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));
        when(scheduler.scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class)))
                .thenThrow(new SchedulerException("quartz hiccup"))
                .thenReturn(null);

        assertThatCode(() -> subject().wakeQueueHead()).doesNotThrowAnyException();

        verify(scheduler, times(2)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void aHeadWhoseExecutorJustRefusedItWaitsForItsOwnTick() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeadExecutableJobIds()).thenReturn(List.of(3, 11));
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));
        ScheduleJobService service = subject();
        service.executorUnavailable(3);

        service.wakeQueueHead();

        verify(jobRepository, never()).getReferenceById(3);
        verify(jobRepository).getReferenceById(11);
        verify(scheduler, times(1)).scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void wakesAtMostABoundedNumberOfQueueHeads() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        List<Integer> heads = IntStream.rangeClosed(1, ScheduleJobService.MAX_QUEUE_HEADS_WOKEN + 10).boxed().toList();
        when(jobRepository.findPerTargetQueueHeadExecutableJobIds()).thenReturn(heads);
        when(jobRepository.getReferenceById(anyInt())).thenAnswer(invocation -> job(invocation.getArgument(0)));

        subject().wakeQueueHead();

        verify(scheduler, times(ScheduleJobService.MAX_QUEUE_HEADS_WOKEN))
                .scheduleJob(any(org.quartz.JobDetail.class), any(org.quartz.Trigger.class));
    }

    @Test
    void perTargetHeadsFollowTheAdmissionLadder() {
        reconciliationProperties.setPerTargetFifoEnabled(true);
        when(jobRepository.findPerTargetQueueHeadJobIds()).thenReturn(List.of());
        when(jobRepository.findPerTargetQueueHeadExecutableNotDeferredJobIds()).thenReturn(List.of());

        reconciliationProperties.setAdmissionGuardEnabled(false);
        subject().wakeQueueHead();
        verify(jobRepository).findPerTargetQueueHeadJobIds();

        reconciliationProperties.setAdmissionGuardEnabled(true);
        dispatchRetryProperties.setAdmissionDeferralEnabled(true);
        subject().wakeQueueHead();
        verify(jobRepository).findPerTargetQueueHeadExecutableNotDeferredJobIds();
        verify(jobRepository, never()).findPerTargetQueueHeadExecutableJobIds();
    }
}
