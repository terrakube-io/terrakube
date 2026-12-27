package io.terrakube.api.plugin.softdelete;

import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import io.terrakube.api.plugin.scheduler.JobStatusChangeService;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.repository.AnnouncementRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;

class SoftDeleteServiceTest {

    private final ScheduleJobService scheduleJobService = mock(ScheduleJobService.class);
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final JobStatusChangeService jobStatusChangeService = mock(JobStatusChangeService.class);
    private final AnnouncementRepository announcementRepository = mock(AnnouncementRepository.class);
    private final WebhookRepository webhookRepository = mock(WebhookRepository.class);
    private final RepoWebhookSyncScheduler repoWebhookSyncScheduler = mock(RepoWebhookSyncScheduler.class);
    private final JobOutcomeMetrics outcomes = mock(JobOutcomeMetrics.class);
    private final SoftDeleteService subject = new SoftDeleteService(scheduleJobService, null, null,
            jobRepository, outcomes, null, jobStatusChangeService, announcementRepository, webhookRepository,
            repoWebhookSyncScheduler);

    private Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        return workspace;
    }

    @Test
    void cancellingTheJobsOfADeletedWorkspaceRunsTheStatusChangeFollowUp() throws Exception {
        Workspace workspace = workspace();
        Job job = new Job();
        job.setId(9);
        job.setStatus(JobStatus.waitingApproval);
        doReturn(List.of(9)).when(jobRepository).findActiveJobIdsByWorkspace(workspace.getId().toString());
        doReturn(Optional.of(job)).when(jobRepository).findById(9);
        doReturn(1).when(jobRepository).updateStatusById(JobStatus.cancelled, 9);

        subject.disableWorkspaceJobs(workspace);

        verify(scheduleJobService).deleteJobContext(9);
        verify(jobRepository).updateStatusById(JobStatus.cancelled, 9);
        assertThat(job.getStatus()).isEqualTo(JobStatus.cancelled);
        verify(jobStatusChangeService).afterStatusChanged(job);
        verify(outcomes).afterWrite(job.getVia(), JobStatus.cancelled);
    }

    @Test
    void concurrentCancellationIsNotCountedAgain() {
        Workspace workspace = workspace();
        doReturn(List.of(9)).when(jobRepository).findActiveJobIdsByWorkspace(workspace.getId().toString());
        doReturn(0).when(jobRepository).updateStatusById(JobStatus.cancelled, 9);

        subject.disableWorkspaceJobs(workspace);

        verifyNoInteractions(outcomes, jobStatusChangeService);
    }

    @Test
    void aJobThatFailsToCancelDoesNotStopTheNext() throws Exception {
        Workspace workspace = workspace();
        Job second = new Job();
        second.setId(11);
        doReturn(List.of(10, 11)).when(jobRepository).findActiveJobIdsByWorkspace(workspace.getId().toString());
        org.mockito.Mockito.doThrow(new RuntimeException("quartz")).when(scheduleJobService).deleteJobContext(10);
        doReturn(Optional.of(second)).when(jobRepository).findById(11);
        doReturn(1).when(jobRepository).updateStatusById(JobStatus.cancelled, 11);

        subject.disableWorkspaceJobs(workspace);

        verify(jobRepository, never()).updateStatusById(JobStatus.cancelled, 10);
        verify(jobRepository).updateStatusById(JobStatus.cancelled, 11);
        verify(jobStatusChangeService).afterStatusChanged(second);
    }

    @Test
    void deletingAWorkspaceWithASharedWebhookSyncsItsRepositoryAfterCommit() {
        Workspace workspace = workspace();
        workspace.setSource("https://github.com/Acme/Infra.git");
        doReturn(1L).when(webhookRepository).countMigratedV2ByWorkspaceId(workspace.getId());

        subject.syncSharedWebhookOfDeletedWorkspace(workspace);

        verify(repoWebhookSyncScheduler).scheduleSyncAfterCommit("https://github.com/acme/infra", null);
    }

    @Test
    void deletingAWorkspaceWithoutASharedWebhookSchedulesNoSync() {
        Workspace workspace = workspace();
        workspace.setSource("https://github.com/acme/infra.git");
        doReturn(0L).when(webhookRepository).countMigratedV2ByWorkspaceId(workspace.getId());

        subject.syncSharedWebhookOfDeletedWorkspace(workspace);

        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void deletingAWorkspaceWithoutARepositorySchedulesNoSync() {
        subject.syncSharedWebhookOfDeletedWorkspace(workspace());

        verifyNoInteractions(webhookRepository, repoWebhookSyncScheduler);
    }

    @Test
    void aFailedSyncRequestDoesNotFailTheDeletion() {
        Workspace workspace = workspace();
        workspace.setSource("https://github.com/acme/infra.git");
        doReturn(1L).when(webhookRepository).countMigratedV2ByWorkspaceId(workspace.getId());
        doThrow(new IllegalStateException("scheduler down")).when(repoWebhookSyncScheduler)
                .scheduleSyncAfterCommit(anyString(), any());

        assertThatCode(() -> subject.syncSharedWebhookOfDeletedWorkspace(workspace)).doesNotThrowAnyException();
    }

    @Test
    void disablingWorkspaceSchedulesDeletesCustomDriftTrigger() throws Exception {
        io.terrakube.api.rs.Organization org = new io.terrakube.api.rs.Organization();
        org.setId(UUID.randomUUID());
        Workspace workspace = workspace();
        workspace.setOrganization(org);
        workspace.setSchedule(List.of());
        org.quartz.Scheduler mockScheduler = mock(org.quartz.Scheduler.class);
        SoftDeleteService serviceWithScheduler = new SoftDeleteService(scheduleJobService, null, null,
                jobRepository, outcomes, mockScheduler, jobStatusChangeService, announcementRepository, webhookRepository,
                repoWebhookSyncScheduler);

        serviceWithScheduler.disableWorkspaceSchedules(workspace);

        verify(scheduleJobService).deleteWorkspaceDriftTrigger(workspace.getId().toString());
    }
}
