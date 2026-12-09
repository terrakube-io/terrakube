package io.terrakube.api.plugin.scheduler.webhook;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Quartz job executed at API startup when webhook v1 is disabled, migrating any remaining
 * workspaces from legacy v1 webhooks to shared v2 repository webhooks.
 *
 * <p>{@code @DisallowConcurrentExecution} ensures Quartz never runs overlapping instances of
 * this migration job across cluster replicas or misfires.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
@RequiredArgsConstructor
public class WebhookV1ToV2MigrationJob implements Job {

    private final WebhookV1ToV2MigrationService migrationService;

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        log.info("Starting Quartz webhook v1->v2 startup migration job");
        WebhookV1ToV2MigrationService.MigrationSummary summary = migrationService.migrateAllUnmigrated();
        if (summary.failed() > 0) {
            log.warn("Finished Quartz webhook v1->v2 startup migration job with errors (migrated={}, skipped={}, failed={})",
                    summary.migrated(), summary.skipped(), summary.failed());
        } else {
            log.info("Finished Quartz webhook v1->v2 startup migration job (migrated={}, skipped={}, failed={})",
                    summary.migrated(), summary.skipped(), summary.failed());
        }
    }
}
