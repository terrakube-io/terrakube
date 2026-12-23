package io.terrakube.api.plugin.scheduler.configuration;

import io.terrakube.api.plugin.scheduler.drift.WorkspaceDriftEvaluationJob;
import io.terrakube.api.plugin.logs.LogsProperties;
import io.terrakube.api.plugin.policy.PolicyProperties;
import io.terrakube.api.plugin.scheduler.logs.DeleteJobLogStreamJob;
import io.terrakube.api.plugin.scheduler.notification.NotificationOutboxPollerJob;
import io.terrakube.api.plugin.scheduler.notification.NotificationOutboxRetentionJob;
import io.terrakube.api.plugin.scheduler.policy.PolicyDriftEvaluationJob;
import io.terrakube.api.plugin.scheduler.policy.PolicyEvaluationRetentionJob;
import io.terrakube.api.plugin.scheduler.trigger.RunTriggerEventPollerJob;
import io.terrakube.api.plugin.scheduler.trigger.RunTriggerEventRetentionJob;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookDeliveryPollerJob;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookDeliveryRetentionJob;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookOrphanSweepJob;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import org.quartz.CronScheduleBuilder;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Quartz jobs that run on a fixed or property-driven schedule. Spring Boot registers these beans with
 * the scheduler at startup and, with spring.quartz.overwrite-existing-jobs=true, replaces the stored
 * job and trigger rows so schedule changes take effect.
 */
@Configuration
public class FixedScheduleJobsConfiguration {

    private static final String NOTIFICATION_OUTBOX_POLLER = "TerrakubeV2_NotificationOutboxPoller";
    private static final String NOTIFICATION_OUTBOX_RETENTION = "TerrakubeV2_NotificationOutboxRetention";
    private static final String RUN_TRIGGER_EVENT_POLLER = "TerrakubeV2_RunTriggerEventPoller";
    private static final String RUN_TRIGGER_EVENT_RETENTION = "TerrakubeV2_RunTriggerEventRetention";
    private static final String REPO_WEBHOOK_DELIVERY_POLLER = "TerrakubeV2_RepoWebhookDeliveryPoller";
    private static final String REPO_WEBHOOK_DELIVERY_RETENTION = "TerrakubeV2_RepoWebhookDeliveryRetention";
    private static final String REPO_WEBHOOK_ORPHAN_SWEEP = "TerrakubeV2_RepoWebhookOrphanSweep";
    private static final String DELETE_JOB_LOG_STREAM = "TerrakubeV2_DeleteJobLogStream";
    private static final String POLICY_DRIFT_EVALUATION = "TerrakubeV2_PolicyDriftEvaluation";
    private static final String POLICY_EVALUATION_RETENTION = "TerrakubeV2_PolicyEvaluationRetention";
    private static final String WORKSPACE_DRIFT_EVALUATION = "TerrakubeV2_WorkspaceDriftEvaluation";

    @Bean
    public JobDetail notificationOutboxPollerJobDetail() {
        return jobDetail(NotificationOutboxPollerJob.class, NOTIFICATION_OUTBOX_POLLER,
                "NotificationOutboxPollerV1", "NotificationOutboxPoller");
    }

    @Bean
    public Trigger notificationOutboxPollerTrigger() {
        return trigger(notificationOutboxPollerJobDetail(), CronScheduleBuilder.cronSchedule("0 * * ? * *"));
    }

    @Bean
    public JobDetail notificationOutboxRetentionJobDetail() {
        return jobDetail(NotificationOutboxRetentionJob.class, NOTIFICATION_OUTBOX_RETENTION,
                "NotificationOutboxRetentionV1", "NotificationOutboxRetention");
    }

    // Once a day at 03:00 - a DELETE sweep has no reason to run on the poller's once-a-minute cadence.
    @Bean
    public Trigger notificationOutboxRetentionTrigger() {
        return trigger(notificationOutboxRetentionJobDetail(), CronScheduleBuilder.cronSchedule("0 0 3 * * ?"));
    }

    @Bean
    public JobDetail runTriggerEventPollerJobDetail() {
        return jobDetail(RunTriggerEventPollerJob.class, RUN_TRIGGER_EVENT_POLLER,
                "RunTriggerEventPollerV1", "RunTriggerEventPoller");
    }

    // Every 10 seconds - faster than notification's once-a-minute cadence, since a cascade's first
    // downstream run should be visibly prompt.
    @Bean
    public Trigger runTriggerEventPollerTrigger() {
        return trigger(runTriggerEventPollerJobDetail(), CronScheduleBuilder.cronSchedule("*/10 * * ? * *"));
    }

    @Bean
    public JobDetail runTriggerEventRetentionJobDetail() {
        return jobDetail(RunTriggerEventRetentionJob.class, RUN_TRIGGER_EVENT_RETENTION,
                "RunTriggerEventRetentionV1", "RunTriggerEventRetention");
    }

    // Once a day at 03:05, a few minutes after notification's own 03:00 retention sweep.
    @Bean
    public Trigger runTriggerEventRetentionTrigger() {
        return trigger(runTriggerEventRetentionJobDetail(), CronScheduleBuilder.cronSchedule("0 5 3 * * ?"));
    }

    @Bean
    public JobDetail repoWebhookDeliveryPollerJobDetail() {
        return jobDetail(RepoWebhookDeliveryPollerJob.class, REPO_WEBHOOK_DELIVERY_POLLER,
                "RepoWebhookDeliveryPollerV1", "RepoWebhookDeliveryPoller");
    }

    @Bean
    public Trigger repoWebhookDeliveryPollerTrigger() {
        return trigger(repoWebhookDeliveryPollerJobDetail(), CronScheduleBuilder.cronSchedule("0 * * ? * *"));
    }

    @Bean
    public JobDetail repoWebhookDeliveryRetentionJobDetail() {
        return jobDetail(RepoWebhookDeliveryRetentionJob.class, REPO_WEBHOOK_DELIVERY_RETENTION,
                "RepoWebhookDeliveryRetentionV1", "RepoWebhookDeliveryRetention");
    }

    // Once a day at 03:30 - offset from the notification outbox retention sweep's 03:00 so the two
    // DELETE sweeps don't contend for the same tables at the same instant.
    @Bean
    public Trigger repoWebhookDeliveryRetentionTrigger() {
        return trigger(repoWebhookDeliveryRetentionJobDetail(), CronScheduleBuilder.cronSchedule("0 30 3 * * ?"));
    }

    @Bean
    public JobDetail repoWebhookOrphanSweepJobDetail() {
        return jobDetail(RepoWebhookOrphanSweepJob.class, REPO_WEBHOOK_ORPHAN_SWEEP,
                "RepoWebhookOrphanSweepV1", "RepoWebhookOrphanSweep");
    }

    // Hourly by default: an unused repo webhook blocks deleting its VCS connection until the sweep finds it.
    @Bean
    public Trigger repoWebhookOrphanSweepTrigger(WebhookProperties webhookProperties) {
        return trigger(repoWebhookOrphanSweepJobDetail(),
                CronScheduleBuilder.cronSchedule(webhookProperties.getOrphanSweep().getCron())
                        .withMisfireHandlingInstructionDoNothing());
    }

    @Bean
    public JobDetail deleteJobLogStreamJobDetail() {
        return jobDetail(DeleteJobLogStreamJob.class, DELETE_JOB_LOG_STREAM, "DeleteJobLogStreamV1", null);
    }

    @Bean
    public Trigger deleteJobLogStreamTrigger(LogsProperties logsProperties) {
        return trigger(deleteJobLogStreamJobDetail(),
                CronScheduleBuilder.cronSchedule(logsProperties.getStreamCleanup().getCron()));
    }

    @Bean
    public JobDetail policyDriftEvaluationJobDetail() {
        return jobDetail(PolicyDriftEvaluationJob.class, POLICY_DRIFT_EVALUATION,
                "PolicyDriftEvaluationV1", "PolicyDriftEvaluation");
    }

    @Bean
    public Trigger policyDriftEvaluationTrigger(PolicyProperties policyProperties) {
        return trigger(policyDriftEvaluationJobDetail(),
                CronScheduleBuilder.cronSchedule(policyProperties.getDrift().getCron())
                        .withMisfireHandlingInstructionDoNothing());
    }

    @Bean
    public JobDetail policyEvaluationRetentionJobDetail() {
        return jobDetail(PolicyEvaluationRetentionJob.class, POLICY_EVALUATION_RETENTION,
                "PolicyEvaluationRetentionV1", "PolicyEvaluationRetention");
    }

    @Bean
    public Trigger policyEvaluationRetentionTrigger(PolicyProperties policyProperties) {
        return trigger(policyEvaluationRetentionJobDetail(),
                CronScheduleBuilder.cronSchedule(policyProperties.getEvaluation().getRetentionCron())
                        .withMisfireHandlingInstructionDoNothing());
    }

    @Bean
    public JobDetail workspaceDriftEvaluationJobDetail() {
        return jobDetail(WorkspaceDriftEvaluationJob.class, WORKSPACE_DRIFT_EVALUATION,
                "WorkspaceDriftEvaluationV1", "WorkspaceDriftEvaluation");
    }

    @Bean
    public Trigger workspaceDriftEvaluationTrigger(
            @Value("${io.terrakube.workspace.drift.cron:0 0 0 * * ?}") String cron) {
        return trigger(workspaceDriftEvaluationJobDetail(),
                CronScheduleBuilder.cronSchedule(cron).withMisfireHandlingInstructionDoNothing());
    }

    /**
     * The job data entry maps the data key to the description, as the old registration classes did;
     * {@code dataKey} is null for jobs that never stored any job data.
     */
    private static JobDetail jobDetail(Class<? extends Job> jobClass, String key, String description, String dataKey) {
        JobDataMap jobDataMap = new JobDataMap();
        if (dataKey != null) {
            jobDataMap.put(dataKey, description);
        }
        return JobBuilder.newJob().ofType(jobClass)
                .storeDurably()
                .setJobData(jobDataMap)
                .withIdentity(key)
                .withDescription(description)
                .build();
    }

    /**
     * The trigger shares its job's name and description, as the old registration classes did. Calling the
     * {@code @Bean} method returns the registered job detail, since the configuration class is proxied.
     */
    private static Trigger trigger(JobDetail jobDetail, CronScheduleBuilder schedule) {
        return TriggerBuilder.newTrigger()
                .startNow()
                .forJob(jobDetail)
                .withIdentity(jobDetail.getKey().getName())
                .withDescription(jobDetail.getDescription())
                .withSchedule(schedule)
                .build();
    }
}
