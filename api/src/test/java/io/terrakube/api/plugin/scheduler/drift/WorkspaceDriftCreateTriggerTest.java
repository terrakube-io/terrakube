package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.scheduler.QueueWakeSignals;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.quartz.CronTrigger;
import org.quartz.JobDetail;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Set;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

class WorkspaceDriftCreateTriggerTest {

    @Test
    @SuppressWarnings("unchecked")
    void createsCustomDriftTriggerWithReplaceTrueAndTimeZone() throws Exception {
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        ScheduleJobService scheduleJobService = new ScheduleJobService(
                scheduler,
                Mockito.mock(StepRepository.class),
                Mockito.mock(JobRepository.class),
                Mockito.mock(ReconciliationProperties.class),
                Mockito.mock(DispatchRetryProperties.class),
                Mockito.mock(PlatformTransactionManager.class),
                Mockito.mock(QueueWakeSignals.class));

        scheduleJobService.createWorkspaceDriftTrigger("ws-123", "0 0 3 * * ?", "America/New_York");

        ArgumentCaptor<JobDetail> detailCaptor = ArgumentCaptor.forClass(JobDetail.class);
        ArgumentCaptor<Set<Trigger>> triggersCaptor = ArgumentCaptor.forClass(Set.class);
        verify(scheduler).scheduleJob(detailCaptor.capture(), triggersCaptor.capture(), eq(true));

        assertThat(detailCaptor.getValue().getKey().getName())
                .isEqualTo(ScheduleJobService.PREFIX_WORKSPACE_DRIFT + "ws-123");
        assertThat(detailCaptor.getValue().getJobDataMap().getString(WorkspaceDriftCustomTriggerJob.WORKSPACE_ID))
                .isEqualTo("ws-123");
        Trigger trigger = triggersCaptor.getValue().iterator().next();
        assertThat(trigger).isInstanceOf(CronTrigger.class);
        CronTrigger cronTrigger = (CronTrigger) trigger;
        assertThat(cronTrigger.getCronExpression()).isEqualTo("0 0 3 * * ?");
        assertThat(cronTrigger.getTimeZone()).isEqualTo(TimeZone.getTimeZone("America/New_York"));
    }
}
