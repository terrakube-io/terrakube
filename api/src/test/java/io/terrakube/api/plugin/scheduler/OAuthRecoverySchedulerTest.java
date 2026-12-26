package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import org.junit.jupiter.api.Test;
import org.quartz.JobDetail;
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

    @Test
    void joiningReplicaLeavesExistingTriggerAlone() throws Exception {
        when(scheduler.checkExists(TRIGGER)).thenReturn(true);
        registration.register();
        verify(scheduler).checkExists(TRIGGER);
        verifyNoMoreInteractions(scheduler);
    }

    @Test
    void concurrentStartupAcceptsOnlyMatchingRegistration() throws Exception {
        when(scheduler.scheduleJob(any(JobDetail.class), any(Trigger.class)))
                .thenThrow(new ObjectAlreadyExistsException("other pod registered"));
        Trigger existing = mock(Trigger.class);
        when(existing.getJobKey()).thenReturn(JOB);
        when(scheduler.getTrigger(TRIGGER)).thenReturn(existing, null);
        registration.register();
        assertThatThrownBy(registration::register).isInstanceOf(ObjectAlreadyExistsException.class);
    }

    @Test
    void disablingRemovesPersistedJob() throws Exception {
        new OAuthRecoveryScheduler(scheduler, false).register();
        verify(scheduler).deleteJob(JOB);
    }

    @Test
    void quartzDelegatesToSpringWorkerPool() {
        var sweep = mock(OAuthRecoverySweep.class);
        new OAuthRecoveryScheduler.SweepJob(sweep).execute(null);
        verify(sweep).scan();
    }
}
