package io.terrakube.api.plugin.scheduler.webhook;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobExecutionContext;

class WebhookV1ToV2MigrationJobTest {

    @Test
    void jobDisallowsConcurrentExecution() {
        assertTrue(WebhookV1ToV2MigrationJob.class.isAnnotationPresent(DisallowConcurrentExecution.class));
    }

    @Test
    void executeDelegatesToMigrationService() throws Exception {
        WebhookV1ToV2MigrationService service = mock(WebhookV1ToV2MigrationService.class);
        when(service.migrateAllUnmigrated()).thenReturn(new WebhookV1ToV2MigrationService.MigrationSummary(2, 0, 0));

        WebhookV1ToV2MigrationJob job = new WebhookV1ToV2MigrationJob(service);
        job.execute(mock(JobExecutionContext.class));

        verify(service).migrateAllUnmigrated();
    }
}
