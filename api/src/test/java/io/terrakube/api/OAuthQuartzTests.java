package io.terrakube.api;

import io.terrakube.api.plugin.scheduler.OAuthRecoveryScheduler;
import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import org.junit.jupiter.api.Test;
import io.terrakube.api.plugin.scheduler.ScheduleVcs;
import org.quartz.JobBuilder;
import org.quartz.JobKey;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class OAuthQuartzTests extends ServerApplicationTests {
    @MockitoBean OAuthRecoverySweep sweep;

    @Test
    void restartReattachesMissingTriggerWithoutResettingMigration() throws Exception {
        var job = JobKey.jobKey("TerrakubeV2_VcsOAuthRecovery");
        try {
            scheduler.addJob(JobBuilder.newJob(OAuthRecoveryScheduler.SweepJob.class).withIdentity(job)
                    .usingJobData("dispatched", "true").storeDurably().build(), false);
            var registration = new OAuthRecoveryScheduler(scheduler, true);
            registration.register();
            registration.register();
            assertThat(scheduler.getTriggersOfJob(job)).hasSize(1);
            assertThat(scheduler.getJobDetail(job).getJobDataMap().getString("dispatched")).isEqualTo("true");
        } finally {
            scheduler.deleteJob(job);
        }
    }

    @Test
    void jdbcSchedulerInvokesSpringSweepAndReusesOneTrigger() throws Exception {
        var job = JobKey.jobKey("TerrakubeV2_VcsOAuthRecovery");
        var legacy = JobKey.jobKey("TerrakubeV2_Vcs_custom-callback");
        var other = JobKey.jobKey("Other_Vcs_custom-callback");
        try {
            for (var key : java.util.List.of(legacy, other)) {
                scheduler.addJob(JobBuilder.newJob(ScheduleVcs.class).withIdentity(key).storeDurably().build(), false);
            }
            when(sweep.scan()).thenReturn(false, true);
            new OAuthRecoveryScheduler(scheduler, true).register();
            new OAuthRecoveryScheduler(scheduler, true).register();
            verify(sweep, timeout(10_000)).scan();
            assertThat(scheduler.getTriggersOfJob(job)).hasSize(1);
            assertThat(scheduler.checkExists(legacy)).isTrue();
            scheduler.triggerJob(job);
            await().until(() -> scheduler.getJobDetail(job).getJobDataMap().containsKey("dispatched"));
            // A replica joining between dispatch and cleanup must preserve the migration marker.
            new OAuthRecoveryScheduler(scheduler, true).register();
            assertThat(scheduler.checkExists(legacy)).isTrue();
            assertThat(scheduler.getJobDetail(job).getJobDataMap().getString("dispatched")).isEqualTo("true");
            scheduler.triggerJob(job);
            await().until(() -> scheduler.getJobDetail(job).getJobDataMap().containsKey("cleaned"));
            assertThat(scheduler.checkExists(legacy)).isFalse();
            assertThat(scheduler.checkExists(other)).isTrue();
        } finally {
            scheduler.deleteJob(legacy);
            scheduler.deleteJob(other);
            new OAuthRecoveryScheduler(scheduler, false).register();
        }
        assertThat(scheduler.checkExists(job)).isFalse();
    }
}
