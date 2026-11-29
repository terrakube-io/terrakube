package io.terrakube.api.plugin.scheduler.webhook;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quartz.JobDetail;
import org.quartz.JobPersistenceException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.Trigger;

import io.terrakube.api.plugin.vcs.WebhookProperties;

class WebhookV1ToV2MigrationSchedulerTest {

    @Test
    void schedulesOneShotMigrationJobWhenV1DisabledAndStartupEnabled() throws Exception {
        Scheduler scheduler = mock(Scheduler.class);
        WebhookProperties properties = new WebhookProperties();
        properties.getV1().setDisabled(true);
        properties.getV1().setMigrationOnStartup(true);

        WebhookV1ToV2MigrationScheduler migrationScheduler = new WebhookV1ToV2MigrationScheduler(scheduler, properties);
        migrationScheduler.scheduleMigrationOnStartup();

        ArgumentCaptor<JobDetail> jobCaptor = ArgumentCaptor.forClass(JobDetail.class);
        ArgumentCaptor<Trigger> triggerCaptor = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(jobCaptor.capture(), triggerCaptor.capture());

        assertEquals(WebhookV1ToV2MigrationScheduler.JOB_KEY, jobCaptor.getValue().getKey());
        assertEquals(WebhookV1ToV2MigrationJob.class, jobCaptor.getValue().getJobClass());
        assertEquals(WebhookV1ToV2MigrationScheduler.JOB_KEY.getName(), triggerCaptor.getValue().getKey().getName());
    }

    @Test
    void skipsSchedulingWhenV1EnabledOrMigrationOnStartupDisabled() {
        Scheduler scheduler = mock(Scheduler.class);

        WebhookProperties v1Enabled = new WebhookProperties();
        v1Enabled.getV1().setDisabled(false);
        v1Enabled.getV1().setMigrationOnStartup(true);
        new WebhookV1ToV2MigrationScheduler(scheduler, v1Enabled).scheduleMigrationOnStartup();

        WebhookProperties migrationDisabled = new WebhookProperties();
        migrationDisabled.getV1().setDisabled(true);
        migrationDisabled.getV1().setMigrationOnStartup(false);
        new WebhookV1ToV2MigrationScheduler(scheduler, migrationDisabled).scheduleMigrationOnStartup();

        verifyNoInteractions(scheduler);
    }

    @Test
    void ignoresDuplicateJobExceptionsAcrossReplicas() throws Exception {
        Scheduler scheduler = mock(Scheduler.class);
        WebhookProperties properties = new WebhookProperties();
        properties.getV1().setDisabled(true);
        properties.getV1().setMigrationOnStartup(true);
        WebhookV1ToV2MigrationScheduler migrationScheduler = new WebhookV1ToV2MigrationScheduler(scheduler, properties);

        doThrow(new ObjectAlreadyExistsException("already exists"))
                .when(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
        assertDoesNotThrow(migrationScheduler::scheduleMigrationOnStartup);

        doThrow(new JobPersistenceException("unique constraint"))
                .when(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
        assertDoesNotThrow(migrationScheduler::scheduleMigrationOnStartup);
    }
}
