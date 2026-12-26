package io.terrakube.api.plugin.softdelete;

import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.*;
import org.springframework.stereotype.Service;
import io.terrakube.api.plugin.scheduler.JobStatusChangeService;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.plugin.scheduler.workspace.DeleteStorageBackendJob;
import io.terrakube.api.repository.AnnouncementRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.ScheduleRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.schedule.Schedule;

import java.text.ParseException;
import java.util.List;
import java.util.UUID;

@AllArgsConstructor
@Slf4j
@Service
public class SoftDeleteService {

    private static final String PREFIX_JOB_MODULE_DELETE_STORAGE="TerrakubeV2_WorkspaceDeleteStorage";

    ScheduleJobService scheduleJobService;

    ScheduleRepository scheduleRepository;

    WorkspaceRepository workspaceRepository;

    JobRepository jobRepository;
    private final JobOutcomeMetrics outcomes;

    Scheduler scheduler;

    JobStatusChangeService jobStatusChangeService;

    AnnouncementRepository announcementRepository;

    WebhookRepository webhookRepository;

    RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    /**
     * Reconciles the shared (v2) webhook of a deleted workspace's repository once the deletion is
     * committed. The workspace no longer counts as a user of the {@code repo_webhook} row, and when it was
     * the last one, the sync deletes the row; nothing else would, so its VCS connection could not be
     * deleted either.
     */
    public void syncSharedWebhookOfDeletedWorkspace(Workspace workspace) {
        try {
            String repositoryUrl = RepoUrlNormalizer.normalize(workspace.getSource());
            if (repositoryUrl == null || webhookRepository.countMigratedV2ByWorkspaceId(workspace.getId()) == 0) {
                return;
            }
            repoWebhookSyncScheduler.scheduleSyncAfterCommit(repositoryUrl, null);
        } catch (RuntimeException e) {
            log.error("Could not schedule the shared webhook sync for deleted workspace {}", workspace.getId(), e);
        }
    }

    public void disableWorkspaceSchedules(Workspace workspace){
        for(Schedule schedule: workspace.getSchedule()){
            try {
                scheduleJobService.deleteJobTrigger(schedule.getId().toString());
                schedule.setEnabled(false);
                scheduleRepository.save(schedule);
            } catch (ParseException | SchedulerException e) {
                log.error(e.getMessage());
            }
        }

        try {
            scheduleJobService.deleteWorkspaceDriftTrigger(workspace.getId().toString());
        } catch (SchedulerException e) {
            log.error("Could not delete custom drift trigger for workspace {}: {}", workspace.getId(), e.getMessage());
        }

        disableWorkspaceJobs(workspace);
        deleteWorkspaceStorage(workspace);
    }

    public void disableWorkspaceJobs(Workspace workspace) {
        String workspaceId = workspace.getId().toString();
        List<Integer> activeJobIds = jobRepository.findActiveJobIdsByWorkspace(workspaceId);
        log.info("Cancelling active jobs {} for workspace {}", activeJobIds, workspaceId);
        for (Integer jobId : activeJobIds) {
            try {
                scheduleJobService.deleteJobContext(jobId);
                if (jobRepository.updateStatusById(JobStatus.cancelled, jobId) == 0) {
                    continue;
                }
                // The bulk update above bypasses Elide's hooks: publish the live status event and
                // send the notifications a cancelled run normally gets (#3727).
                jobRepository.findById(jobId).ifPresent(job -> {
                    job.setStatus(JobStatus.cancelled);
                    outcomes.afterWrite(job.getVia(), JobStatus.cancelled);
                    jobStatusChangeService.afterStatusChanged(job);
                });
            } catch (Exception e) {
                log.error("Failed to cancel active job {} on deleted workspace {}: {}", jobId, workspaceId, e.getMessage());
            }
        }
    }

    public void deleteWorkspaceStorage(Workspace workspace){
        String workspaceId = workspace.getId().toString();
        String organizationId = workspace.getOrganization().getId().toString();
        // Use a native query so soft-deleted jobs are also included, otherwise the
        // @SQLRestriction on Job would hide them and leave their output data orphaned.
        List<Integer> jobIdList = jobRepository.findAllJobIdsByWorkspaceIncludingDeleted(workspaceId);

        try {
            log.info("Setup job to delete storage for organization {} workspace {} jobs {}", organizationId, workspaceId, jobIdList);
            JobDataMap jobDataMap = new JobDataMap();
            jobDataMap.put("organizationId", organizationId);
            jobDataMap.put("workspaceId", workspaceId);
            jobDataMap.put("jobList", jobIdList);

            JobDetail jobDetail = JobBuilder.newJob().ofType(DeleteStorageBackendJob.class)
                    .storeDurably()
                    .setJobData(jobDataMap)
                    .withIdentity(PREFIX_JOB_MODULE_DELETE_STORAGE + "_" + UUID.randomUUID())
                    .withDescription("WorkspaceDeleteStorage")
                    .build();

            Trigger trigger = TriggerBuilder.newTrigger()
                    .startNow()
                    .forJob(jobDetail)
                    .withIdentity(PREFIX_JOB_MODULE_DELETE_STORAGE + "_" + UUID.randomUUID())
                    .withDescription("WorkspaceDeleteStorageV1")
                    .startNow()
                    .build();

            log.info("Creating schedule to delete workspace data: {}", jobDetail.getKey());
            scheduler.scheduleJob(jobDetail, trigger);
        } catch (SchedulerException e) {
            log.error(e.getMessage());
        }
    }

    public void disableOrganization(Organization organization){
        log.info("Disable Organization Id: {}", organization.getId().toString());

        announcementRepository.deleteByOrganizationId(organization.getId().toString());

        for(Workspace workspace: organization.getWorkspace()){
            log.info("Disable Workspace: {}", workspace.getId().toString());
            disableWorkspaceSchedules(workspace);
            workspace.setDeleted(true);
            workspaceRepository.markDeleted(workspace.getId());
            syncSharedWebhookOfDeletedWorkspace(workspace);
        }

    }
}
