package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftDispatchServiceTest {

    private WorkspaceDriftJobWriter jobWriter;
    private ScheduleJobService scheduleJobService;
    private JobRepository jobRepository;
    private JobNotificationTrigger jobNotificationTrigger;
    private WorkspaceDriftDispatchService service;
    private Workspace workspace;
    private Organization org;

    @BeforeEach
    void setUp() {
        jobWriter = Mockito.mock(WorkspaceDriftJobWriter.class);
        scheduleJobService = Mockito.mock(ScheduleJobService.class);
        jobRepository = Mockito.mock(JobRepository.class);
        jobNotificationTrigger = Mockito.mock(JobNotificationTrigger.class);
        service = new WorkspaceDriftDispatchService(jobWriter, scheduleJobService, jobRepository, 12,
                jobNotificationTrigger);

        org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");
        org.setExecutionMode(ExecutionMode.remote);

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("infra");
        workspace.setOrganization(org);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setDriftDetectionEnabled(true);
        workspace.setDriftAutoRemediate(true);
    }

    @Test
    void dispatchDriftCheckPersistsAndSchedulesQuartzContextAndNotifies() throws Exception {
        Job persisted = new Job();
        persisted.setId(101);
        persisted.setStatus(JobStatus.pending);
        when(jobWriter.persistDriftCheckJob(workspace, "alice")).thenReturn(Optional.of(persisted));

        Optional<Job> result = service.dispatchDriftCheck(workspace, "alice");

        assertThat(result).contains(persisted);
        verify(scheduleJobService).createJobContextAfterCommit(persisted);
        verify(jobNotificationTrigger).notifyStatusChanged(persisted);
    }

    @Test
    void autoRemediateSkipsWhenDisabledLockedInheritedLocalOrActiveJobsExist() throws Exception {
        workspace.setDriftDetectionEnabled(false);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();
        workspace.setDriftDetectionEnabled(true);

        workspace.setDriftAutoRemediate(false);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        workspace.setDriftAutoRemediate(true);
        workspace.setLocked(true);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        workspace.setLocked(false);
        org.setExecutionMode(ExecutionMode.local);
        workspace.setInheritExecutionMode(true);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();
        org.setExecutionMode(ExecutionMode.remote);
        workspace.setInheritExecutionMode(false);

        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of(99));
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        verify(jobWriter, never()).persistAutoRemediateJob(any(), any(Integer.class));
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    void autoRemediateSkipsWhenEarlierRemediationExistsWithinCooldownEvenAfterNewerDriftCheck() {
        // Real order: remediation job 40 ran before drift check 50
        Job earlierRemediation = new Job();
        earlierRemediation.setId(40);
        earlierRemediation.setVia(JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        earlierRemediation.setTriggeredByJobId(30);
        earlierRemediation.setCreatedDate(new Date());
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceAndViaAndTriggeredByJobIdIsNotNullOrderByIdDesc(
                workspace, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue())).thenReturn(Optional.of(earlierRemediation));

        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();
        verify(jobWriter, never()).persistAutoRemediateJob(any(), any(Integer.class));
    }

    @Test
    void autoRemediateDispatchesAfterCommitContextAndNotificationWhenEligible() throws Exception {
        Job remediation = new Job();
        remediation.setId(102);
        remediation.setStatus(JobStatus.pending);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceAndViaAndTriggeredByJobIdIsNotNullOrderByIdDesc(
                workspace, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue())).thenReturn(Optional.empty());
        when(jobWriter.persistAutoRemediateJob(workspace, 50)).thenReturn(Optional.of(remediation));

        Optional<Job> result = service.dispatchAutoRemediateIfEligible(workspace, 50);

        assertThat(result).contains(remediation);
        verify(jobWriter).persistAutoRemediateJob(eq(workspace), eq(50));
        verify(scheduleJobService).createJobContextAfterCommit(remediation);
        verify(jobNotificationTrigger).notifyStatusChanged(remediation);
    }
}
