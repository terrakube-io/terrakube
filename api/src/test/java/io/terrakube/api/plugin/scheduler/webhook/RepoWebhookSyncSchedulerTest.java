package io.terrakube.api.plugin.scheduler.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.withSettings;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.JobPersistenceException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class RepoWebhookSyncSchedulerTest {

    @Mock
    Scheduler scheduler;

    @Mock
    PlatformTransactionManager transactionManager;

    @InjectMocks
    RepoWebhookSyncScheduler subject;

    private static final String URL = "https://github.com/owner/repo";
    private static final JobKey JOB_KEY = RepoWebhookSyncScheduler.jobKeyFor(URL);

    @Test
    void jobKeyIsDeterministicPerUrl() {
        JobKey a = RepoWebhookSyncScheduler.jobKeyFor("https://github.com/owner/repo");
        JobKey b = RepoWebhookSyncScheduler.jobKeyFor("https://github.com/owner/repo");

        assertThat(a).isEqualTo(b);
    }

    @Test
    void jobKeyDiffersPerUrl() {
        JobKey a = RepoWebhookSyncScheduler.jobKeyFor("https://github.com/owner/repo-one");
        JobKey b = RepoWebhookSyncScheduler.jobKeyFor("https://github.com/owner/repo-two");

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void schedulesJobUnderTheDeterministicKey() throws SchedulerException {
        subject.scheduleSync("https://github.com/owner/repo", "ws-1");

        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void coalescesOntoARunThatHasNotStarted() throws SchedulerException {
        // A concurrent caller already scheduled the sync for this exact URL and it has not
        // fired yet: that run reads the current state when it starts.
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        doReturn(List.of(trigger(null))).when(scheduler).getTriggersOfJob(JOB_KEY);
        doReturn(Trigger.TriggerState.NORMAL).when(scheduler).getTriggerState(any());

        assertThatCode(() -> subject.scheduleSync(URL, "ws-1")).doesNotThrowAnyException();

        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void coalescesARaceLossOntoARunThatHasNotStarted() throws SchedulerException {
        // Quartz's ObjectAlreadyExistsException pre-check isn't atomic under
        // real concurrent transactions (proven by
        // RepoWebhookSyncCoalescingIntegrationTest against real Postgres) —
        // the loser of that race can surface a raw JobPersistenceException
        // instead. That must be coalesced too, not propagated.
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new JobPersistenceException("duplicate key value violates unique constraint"));
        doReturn(List.of(trigger(null))).when(scheduler).getTriggersOfJob(JOB_KEY);
        doReturn(Trigger.TriggerState.NORMAL).when(scheduler).getTriggerState(any());

        assertThatCode(() -> subject.scheduleSync(URL, "ws-1")).doesNotThrowAnyException();

        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void runsTheJobAgainWhenTheSyncIsAlreadyRunning() throws SchedulerException {
        // The running job may have read the workspaces before this caller's change, so
        // dropping the request could leave the change unreconciled.
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        doReturn(List.of(trigger(new Date()))).when(scheduler).getTriggersOfJob(JOB_KEY);

        subject.scheduleSync(URL, "ws-1");

        ArgumentCaptor<Trigger> followUp = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(followUp.capture());
        assertThat(followUp.getValue().getJobKey()).isEqualTo(JOB_KEY);
        assertThat(followUp.getValue().getKey().getName()).isEqualTo(JOB_KEY.getName() + "-1");
    }

    @Test
    void callersThatSeeTheSameRunNameTheSameFollowUp() throws SchedulerException {
        // The first caller stores the follow-up; the second one's insert then fails, and on its next
        // attempt it finds the follow-up that has not started yet and coalesces onto it.
        Trigger running = trigger(new Date());
        Trigger storedByTheOtherCaller = trigger(null);
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        when(scheduler.getTriggersOfJob(JOB_KEY))
                .thenAnswer(invocation -> List.of(running))
                .thenAnswer(invocation -> List.of(running, storedByTheOtherCaller));
        when(scheduler.scheduleJob(any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("stored by another caller"));
        doReturn(Trigger.TriggerState.BLOCKED).when(scheduler).getTriggerState(any());

        assertThatCode(() -> subject.scheduleSync(URL, "ws-1")).doesNotThrowAnyException();

        verify(scheduler, times(1)).scheduleJob(any(Trigger.class));
        verify(scheduler, times(2)).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void followUpsAreNumberedAfterTheHighestExistingOne() {
        assertThat(RepoWebhookSyncScheduler.followUpName(JOB_KEY, List.of(named(JOB_KEY.getName()))))
                .isEqualTo(JOB_KEY.getName() + "-1");
        assertThat(RepoWebhookSyncScheduler.followUpName(JOB_KEY,
                List.of(named(JOB_KEY.getName() + "-2"), named(JOB_KEY.getName() + "-7"))))
                .isEqualTo(JOB_KEY.getName() + "-8");
    }

    @Test
    void schedulesTheJobAgainWhenTheRunEndedMeanwhile() throws SchedulerException {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"))
                .thenReturn(new Date());
        doReturn(List.of()).when(scheduler).getTriggersOfJob(JOB_KEY);

        subject.scheduleSync(URL, "ws-1");

        verify(scheduler, times(2)).scheduleJob(any(JobDetail.class), any(Trigger.class));
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void repairsAJobLeftWithoutATrigger() throws SchedulerException {
        // A non-durable job can lose its trigger when the process dies between the two inserts
        // that store them; every later request would otherwise find the job and give up.
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        doReturn(List.of()).when(scheduler).getTriggersOfJob(JOB_KEY);

        subject.scheduleSync(URL, "ws-1");

        verify(scheduler, times(3)).scheduleJob(any(JobDetail.class), any(Trigger.class));
        ArgumentCaptor<Trigger> trigger = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(trigger.capture());
        assertThat(trigger.getValue().getJobKey()).isEqualTo(JOB_KEY);
    }

    @Test
    void doesNotRelyOnATriggerThatWillNeverFire() throws SchedulerException {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        doReturn(List.of(trigger(null))).when(scheduler).getTriggersOfJob(JOB_KEY);
        doReturn(Trigger.TriggerState.ERROR).when(scheduler).getTriggerState(any());

        subject.scheduleSync(URL, "ws-1");

        verify(scheduler).scheduleJob(any(Trigger.class));
    }

    @Test
    void schedulesTheJobAgainWhenTheRunEndsBeforeTheFollowUp() throws SchedulerException {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"))
                .thenReturn(new Date());
        doReturn(List.of(trigger(new Date()))).when(scheduler).getTriggersOfJob(JOB_KEY);
        when(scheduler.scheduleJob(any(Trigger.class)))
                .thenThrow(new JobPersistenceException("The job referenced by the trigger does not exist."));

        subject.scheduleSync(URL, "ws-1");

        verify(scheduler, times(2)).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void retriesWhenTheJobCannotBeReadWhileAnotherCallerStoresIt() throws SchedulerException {
        // The trigger row exists, but its simple-trigger row is not stored yet.
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        when(scheduler.getTriggersOfJob(JOB_KEY))
                .thenThrow(new JobPersistenceException("Couldn't obtain triggers for job: No record found"))
                .thenAnswer(invocation -> List.of(trigger(null)));
        doReturn(Trigger.TriggerState.NORMAL).when(scheduler).getTriggerState(any());

        assertThatCode(() -> subject.scheduleSync(URL, "ws-1")).doesNotThrowAnyException();

        verify(scheduler, times(2)).scheduleJob(any(JobDetail.class), any(Trigger.class));
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void schedulesRightAwayWithoutATransaction() throws SchedulerException {
        subject.scheduleSyncAfterCommit(URL, null);

        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void waitsForTheCommitInsideATransaction() throws SchedulerException {
        TransactionSynchronizationManager.initSynchronization();
        try {
            subject.scheduleSyncAfterCommit(URL, null);
            verify(scheduler, never()).scheduleJob(any(JobDetail.class), any(Trigger.class));

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
        // Not in a transaction of its own: on PostgreSQL a lost insert race would abort it, and the
        // follow-up and the retries in that transaction would fail too.
        ArgumentCaptor<TransactionDefinition> definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactionManager).getTransaction(definition.capture());
        assertThat(definition.getValue().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    @Test
    void givesUpWithoutThrowingWhenTheJobCannotBeJoined() throws SchedulerException {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("already scheduled"));
        when(scheduler.getTriggersOfJob(JOB_KEY))
                .thenThrow(new JobPersistenceException("Couldn't obtain triggers for job"));

        assertThatCode(() -> subject.scheduleSync(URL, "ws-1")).doesNotThrowAnyException();

        verify(scheduler, times(3)).getTriggersOfJob(JOB_KEY);
    }

    private static Trigger trigger(Date previousFireTime) {
        Trigger trigger = mock(Trigger.class, withSettings().strictness(Strictness.LENIENT));
        when(trigger.getPreviousFireTime()).thenReturn(previousFireTime);
        when(trigger.getKey()).thenReturn(new TriggerKey(JOB_KEY.getName(), JOB_KEY.getGroup()));
        return trigger;
    }

    private static Trigger named(String name) {
        Trigger trigger = mock(Trigger.class);
        when(trigger.getKey()).thenReturn(new TriggerKey(name, JOB_KEY.getGroup()));
        return trigger;
    }

    @Test
    void wrapsOtherSchedulerExceptions() throws SchedulerException {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new SchedulerException("boom"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> subject.scheduleSync("https://github.com/owner/repo", "ws-1"));
        verify(scheduler, never()).triggerJob(any());
    }
}
