package io.terrakube.api.plugin.scheduler.webhook;

import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.JobPersistenceException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import lombok.extern.slf4j.Slf4j;

/**
 * Schedules {@link WebhookV1ToV2MigrationJob} once on API startup when webhook v1 is disabled,
 * using a deterministic {@link JobKey} so multi-replica deployments coalesce onto one execution
 * in the clustered Quartz JDBC job store.
 */
@Slf4j
@Service
public class WebhookV1ToV2MigrationScheduler {

    static final JobKey JOB_KEY = new JobKey("TerrakubeV2_WebhookV1ToV2Migration", "webhook-v1-migration");

    private final Scheduler scheduler;
    private final WebhookProperties webhookProperties;
    private final WebhookV1ToV2MigrationTransactions transactions;

    @Autowired
    public WebhookV1ToV2MigrationScheduler(@Autowired(required = false) Scheduler scheduler,
            WebhookProperties webhookProperties,
            WebhookV1ToV2MigrationTransactions transactions) {
        this.scheduler = scheduler;
        this.webhookProperties = webhookProperties;
        this.transactions = transactions;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void scheduleMigrationOnStartup() {
        if (!webhookProperties.getV1().isDisabled()) {
            log.info("Webhook v1 is enabled; skipping startup v1->v2 migration job");
            return;
        }
        if (!webhookProperties.getV1().isMigrationOnStartup()) {
            long remaining = transactions != null
                    ? transactions.countUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES)
                    : 0;
            if (remaining > 0) {
                log.warn("Webhook v1 is disabled (404) and startup migration is disabled, but {} unmigrated v1 webhook(s) remain; enable io.terrakube.webhook.v1.migration-on-startup or set WebhookV1Disabled=false to avoid dropped deliveries",
                        remaining);
            } else {
                log.info("Webhook v1->v2 startup migration job is disabled by configuration");
            }
            return;
        }
        if (scheduler == null) {
            log.warn("Quartz scheduler is not available; skipping webhook v1->v2 startup migration");
            return;
        }

        JobDetail jobDetail = JobBuilder.newJob(WebhookV1ToV2MigrationJob.class)
                .withIdentity(JOB_KEY)
                .withDescription("Migrate remaining webhook v1 workspaces to webhook v2 on startup")
                .storeDurably(false)
                .build();

        Trigger trigger = TriggerBuilder.newTrigger()
                .forJob(jobDetail)
                .withIdentity(JOB_KEY.getName(), JOB_KEY.getGroup())
                .startNow()
                .build();

        try {
            scheduler.scheduleJob(jobDetail, trigger);
            log.info("Scheduled webhook v1->v2 startup migration job {}", JOB_KEY);
        } catch (ObjectAlreadyExistsException _) {
            log.info("Webhook v1->v2 startup migration job {} is already scheduled by another replica", JOB_KEY);
        } catch (JobPersistenceException e) {
            log.info("Webhook v1->v2 startup migration job {} lost race to schedule on another replica", JOB_KEY, e);
        } catch (SchedulerException e) {
            log.error("Failed to schedule webhook v1->v2 startup migration job: {}", e.getMessage(), e);
        }
    }
}
