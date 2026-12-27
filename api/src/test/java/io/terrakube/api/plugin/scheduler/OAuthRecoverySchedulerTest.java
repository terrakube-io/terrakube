package io.terrakube.api.plugin.scheduler;

import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.quartz.TriggerBuilder;
import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import org.junit.jupiter.api.Test;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.mockito.ArgumentCaptor;

import static io.terrakube.api.plugin.scheduler.OAuthRecoveryScheduler.JOB;
import static io.terrakube.api.plugin.scheduler.OAuthRecoveryScheduler.TRIGGER;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OAuthRecoverySchedulerTest {
    private final Scheduler scheduler = mock(Scheduler.class);
    private final OAuthRecoveryScheduler registration = new OAuthRecoveryScheduler(scheduler, true);

    @Test
    void interruptedCleanupRetriesAndProtectsUnrelatedJobClasses() throws Exception {
        var legacy = JobBuilder.newJob(ScheduleVcs.class).withIdentity("TerrakubeV2_Vcs_callback").build();
        var unrelated = JobBuilder.newJob(ScheduleJob.class).withIdentity("TerrakubeV2_Vcs_unrelated").build();
        var detail = JobBuilder.newJob(OAuthRecoveryScheduler.SweepJob.class)
                .withIdentity(JOB).usingJobData("dispatched", "true").build();
        var context = mock(JobExecutionContext.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getJobDetail()).thenReturn(detail);
        when(scheduler.getJobKeys(any())).thenReturn(java.util.Set.of(legacy.getKey(), unrelated.getKey()));
        when(scheduler.getJobDetail(legacy.getKey())).thenReturn(legacy);
        when(scheduler.getJobDetail(unrelated.getKey())).thenReturn(unrelated);
        when(scheduler.deleteJob(legacy.getKey())).thenThrow(new SchedulerException("down")).thenReturn(true);
        var sweep = mock(OAuthRecoverySweep.class);
        when(sweep.scan()).thenReturn(true);
        var job = new OAuthRecoveryScheduler.SweepJob(sweep);
        assertThatThrownBy(() -> job.execute(context)).isInstanceOf(JobExecutionException.class);
        assertThat(detail.getJobDataMap().containsKey("cleaned")).isFalse();
        job.execute(context);
        job.execute(context);
        verify(scheduler, times(2)).deleteJob(legacy.getKey());
        verify(scheduler, never()).deleteJob(unrelated.getKey());
    }

    @Test
    void firstSuccessRecordsDispatchBeforeCleanup() throws Exception {
        var detail = JobBuilder.newJob(OAuthRecoveryScheduler.SweepJob.class).withIdentity(JOB).build();
        var context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(detail);
        var sweep = mock(OAuthRecoverySweep.class);
        when(sweep.scan()).thenReturn(false, true, false);
        var job = new OAuthRecoveryScheduler.SweepJob(sweep);
        job.execute(context);
        assertThat(detail.getJobDataMap().containsKey("dispatched")).isFalse();
        job.execute(context);
        assertThat(detail.getJobDataMap().getString("dispatched")).isEqualTo("true");
        job.execute(context);
        assertThat(detail.getJobDataMap().containsKey("cleaned")).isFalse();
        verify(context, never()).getScheduler();
    }

    @Test
    void oneRepeatingTriggerStartsImmediatelyAndCatchesUpAfterDowntime() throws Exception {
        long before = System.currentTimeMillis();
        registration.register();
        var job = ArgumentCaptor.forClass(JobDetail.class);
        var trigger = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(job.capture(), trigger.capture());
        assertThat(job.getValue().getKey()).isEqualTo(JOB);
        assertThat(job.getValue().isConcurrentExecutionDisallowed()).isTrue();
        var schedule = (SimpleTrigger) trigger.getValue();
        assertThat(schedule.getJobKey()).isEqualTo(JOB);
        assertThat(schedule.getKey()).isEqualTo(TRIGGER);
        assertThat(schedule.getStartTime().getTime()).isBetween(before, System.currentTimeMillis());
        assertThat(schedule.getRepeatInterval()).isEqualTo(15_000);
        assertThat(schedule.getRepeatCount()).isEqualTo(SimpleTrigger.REPEAT_INDEFINITELY);
        assertThat(schedule.getMisfireInstruction()).isEqualTo(SimpleTrigger.MISFIRE_INSTRUCTION_RESCHEDULE_NOW_WITH_EXISTING_REPEAT_COUNT);
    }

    @ParameterizedTest
    @EnumSource(value = Trigger.TriggerState.class, names = {"NORMAL", "PAUSED", "BLOCKED", "ERROR"})
    void onlyErroredTriggersAreReset(Trigger.TriggerState state) throws Exception {
        when(scheduler.getTrigger(TRIGGER)).thenReturn(TriggerBuilder.newTrigger().forJob(JOB).build());
        when(scheduler.getJobDetail(JOB)).thenReturn(JobBuilder.newJob(OAuthRecoveryScheduler.SweepJob.class)
                .withIdentity(JOB).build());
        when(scheduler.getTriggerState(TRIGGER)).thenReturn(state);
        registration.register();
        verify(scheduler, times(state == Trigger.TriggerState.ERROR ? 1 : 0)).resetTriggerFromErrorState(TRIGGER);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
        verify(scheduler, never()).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void refusesToRepairUnrelatedJobs() throws Exception {
        when(scheduler.getJobDetail(JOB)).thenReturn(JobBuilder.newJob(ScheduleJob.class).withIdentity(JOB).build());
        assertThatThrownBy(registration::register).isInstanceOf(SchedulerException.class);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void concurrentStartupAcceptsOnlyMatchingRegistration() throws Exception {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("other pod registered"));
        Trigger existing = mock(Trigger.class);
        when(existing.getJobKey()).thenReturn(JOB);
        when(scheduler.getTrigger(TRIGGER)).thenReturn(null, existing, null, null);
        when(scheduler.getJobDetail(JOB)).thenReturn(null,
                JobBuilder.newJob(OAuthRecoveryScheduler.SweepJob.class).withIdentity(JOB).build(), null);
        registration.register();
        assertThatThrownBy(registration::register).isInstanceOf(ObjectAlreadyExistsException.class);
    }

    @Test
    void disablingRemovesPersistedJob() throws Exception {
        new OAuthRecoveryScheduler(scheduler, false).register();
        verify(scheduler).deleteJob(JOB);
    }

    @Test
    void quartzDelegatesToSpringWorkerPool() throws Exception {
        var sweep = mock(OAuthRecoverySweep.class);
        new OAuthRecoveryScheduler.SweepJob(sweep).execute(null);
        verify(sweep).scan();
    }
}
