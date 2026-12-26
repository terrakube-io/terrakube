package io.terrakube.api;

import io.terrakube.api.plugin.scheduler.OAuthRecoveryScheduler;
import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class OAuthQuartzTests extends ServerApplicationTests {
    @MockitoBean OAuthRecoverySweep sweep;

    @Test
    void jdbcSchedulerInvokesSpringSweepAndReusesOneTrigger() throws Exception {
        var job = JobKey.jobKey("TerrakubeV2_VcsOAuthRecovery");
        try {
            new OAuthRecoveryScheduler(scheduler, true).register();
            new OAuthRecoveryScheduler(scheduler, true).register();
            verify(sweep, timeout(10_000)).scan();
            assertThat(scheduler.getTriggersOfJob(job)).hasSize(1);
        } finally {
            new OAuthRecoveryScheduler(scheduler, false).register();
        }
        assertThat(scheduler.checkExists(job)).isFalse();
    }
}
