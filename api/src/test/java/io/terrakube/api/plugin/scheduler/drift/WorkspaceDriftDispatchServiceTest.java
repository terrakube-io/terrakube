package io.terrakube.api.plugin.scheduler.drift;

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
    private WorkspaceDriftDispatchService service;
    private Workspace workspace;

    @BeforeEach
    void setUp() {
        jobWriter = Mockito.mock(WorkspaceDriftJobWriter.class);
        scheduleJobService = Mockito.mock(ScheduleJobService.class);
        jobRepository = Mockito.mock(JobRepository.class);
        service = new WorkspaceDriftDispatchService(jobWriter, scheduleJobService, jobRepository, 12);

        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("infra");
        workspace.setOrganization(org);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setDriftAutoRemediate(true);
    }

    @Test
    void dispatchDriftCheckPersistsAndSchedulesQuartzContext() throws Exception {
        Job persisted = new Job();
        persisted.setId(101);
        persisted.setStatus(JobStatus.pending);
        when(jobWriter.persistDriftCheckJob(workspace, "alice")).thenReturn(persisted);

        Job result = service.dispatchDriftCheck(workspace, "alice");

        assertThat(result).isSameAs(persisted);
        verify(scheduleJobService).createJobContext(persisted);
    }

    @Test
    void autoRemediateSkipsWhenDisabledLockedLocalOrActiveJobsExist() throws Exception {
        workspace.setDriftAutoRemediate(false);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        workspace.setDriftAutoRemediate(true);
        workspace.setLocked(true);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        workspace.setLocked(false);
        workspace.setExecutionMode(ExecutionMode.local);
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        workspace.setExecutionMode(ExecutionMode.remote);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of(99));
        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();

        verify(jobWriter, never()).persistAutoRemediateJob(any(), any(Integer.class));
        verify(scheduleJobService, never()).createJobContext(any());
    }

    @Test
    void autoRemediateSkipsWhenRecentRemediationExistsWithinCooldown() {
        Job recent = new Job();
        recent.setId(88);
        recent.setVia(JobVia.WORKSPACE_DRIFT.getValue());
        recent.setTriggeredByJobId(40);
        recent.setCreatedDate(new Date());
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(recent));

        assertThat(service.dispatchAutoRemediateIfEligible(workspace, 50)).isEmpty();
        verify(jobWriter, never()).persistAutoRemediateJob(any(), any(Integer.class));
    }

    @Test
    void autoRemediateDispatchesWhenEligible() throws Exception {
        Job remediation = new Job();
        remediation.setId(102);
        remediation.setStatus(JobStatus.pending);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.empty());
        when(jobWriter.persistAutoRemediateJob(workspace, 50)).thenReturn(remediation);

        Optional<Job> result = service.dispatchAutoRemediateIfEligible(workspace, 50);

        assertThat(result).contains(remediation);
        verify(jobWriter).persistAutoRemediateJob(eq(workspace), eq(50));
        verify(scheduleJobService).createJobContext(remediation);
    }
}
