package io.terrakube.api.plugin.scheduler.workspace;

import lombok.extern.slf4j.Slf4j;
import org.quartz.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@Slf4j
public class ScheduleWorkspaceMigrationService {

    private static final String JOB_PREFIX = "WorkspaceMigration_";
    private static final String JOB_GROUP = "WorkspaceMigrationGroup";

    @Autowired
    private Scheduler scheduler;

    public void triggerWorkspaceMigration(String organizationId, String projectId) {
        try {
            String jobId = JOB_PREFIX + organizationId;
            JobKey jobKey = new JobKey(jobId, JOB_GROUP);

            JobDataMap jobDataMap = new JobDataMap();
            jobDataMap.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId);
            jobDataMap.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId);

            JobDetail jobDetail = JobBuilder.newJob(MigrateWorkspaceProjectJob.class)
                    .withIdentity(jobKey)
                    .usingJobData(jobDataMap)
                    .build();

            Trigger trigger = TriggerBuilder.newTrigger()
                    .withIdentity(JOB_PREFIX + UUID.randomUUID(), JOB_GROUP)
                    .startNow()
                    .build();

            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }

            scheduler.scheduleJob(jobDetail, trigger);
            log.info("Scheduled workspace migration job for organization {} to project {}", organizationId, projectId);
        } catch (SchedulerException e) {
            log.error("Failed to schedule workspace migration job for organization {}: {}", organizationId, e.getMessage(), e);
        }
    }
}