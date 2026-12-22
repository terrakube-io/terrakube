package io.terrakube.api.plugin.scheduler.workspace;

import lombok.extern.slf4j.Slf4j;
import org.quartz.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@Slf4j
public class ScheduleWorkspaceMigrationService {

    private static final String JOB_PREFIX = "WorkspaceMigration_";
    private static final String JOB_GROUP = "WorkspaceMigrationGroup";

    @Autowired
    private Scheduler scheduler;

    @Autowired
    private WorkspaceMigrationPending pending;

    public void triggerWorkspaceMigration(String organizationId, String projectId) {
        String canonicalOrganizationId = UUID.fromString(organizationId).toString();
        String canonicalProjectId = UUID.fromString(projectId).toString();
        try {
            if (scheduleWorkspaceMigration(canonicalOrganizationId, canonicalProjectId)) {
                log.info("Scheduled workspace migration job for organization {} to project {}", canonicalOrganizationId,
                        canonicalProjectId);
            }
        } catch (SchedulerException e) {
            log.error("Failed to schedule workspace migration job for organization {}: {}",
                    canonicalOrganizationId, e.getMessage(), e);
        }
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void recoverPendingMigrations() {
        for (WorkspaceMigrationPending.Migration migration : pending.migrations()) {
            String organizationId = migration.organizationId().toString();
            String projectId = migration.projectId().toString();
            try {
                scheduleWorkspaceMigration(organizationId, projectId);
            } catch (SchedulerException e) {
                log.error("Failed to recover workspace migration job for organization {}: {}", organizationId,
                        e.getMessage(), e);
            }
        }
    }

    private boolean scheduleWorkspaceMigration(String organizationId, String projectId)
            throws SchedulerException {
        JobKey jobKey = new JobKey(JOB_PREFIX + organizationId + "_" + projectId, JOB_GROUP);
        if (scheduler.checkExists(jobKey)) {
            return false;
        }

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

        try {
            scheduler.scheduleJob(jobDetail, trigger);
            return true;
        } catch (ObjectAlreadyExistsException e) {
            log.debug("Workspace migration job {} was already scheduled by another replica", jobKey);
            return false;
        } catch (JobPersistenceException e) {
            if (scheduler.checkExists(jobKey)) {
                log.debug("Workspace migration job {} won a concurrent scheduling race", jobKey, e);
                return false;
            }
            throw e;
        }
    }
}