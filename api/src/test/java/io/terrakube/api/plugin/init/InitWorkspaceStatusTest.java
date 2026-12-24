package io.terrakube.api.plugin.init;

import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InitWorkspaceStatusTest {

    @Mock
    OrganizationRepository organizationRepository;
    @Mock
    WorkspaceRepository workspaceRepository;
    @Mock
    JobRepository jobRepository;
    @Mock
    WorkspaceJobStatusService workspaceJobStatusService;

    InitWorkspaceStatus init;
    Organization organization = new Organization();
    Workspace workspace = new Workspace();

    @BeforeEach
    void setUp() {
        init = new InitWorkspaceStatus(organizationRepository, workspaceRepository, jobRepository, workspaceJobStatusService);
        when(organizationRepository.findAll()).thenReturn(List.of(organization));
        when(workspaceRepository.findWorkspacesByOrganization(organization)).thenReturn(Optional.of(List.of(workspace)));
    }

    private Job lastJob() {
        Job job = new Job();
        job.setId(5);
        job.setStatus(JobStatus.pending);
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(job));
        return job;
    }

    @Test
    void aWorkspaceThatShowsTheWrongStatusIsFixed() {
        Job job = lastJob();
        Date date = new Date(1_000_000_000L);
        workspace.setLastJobStatus(JobStatus.pending);
        when(workspaceJobStatusService.shownFor(eq(job), any()))
                .thenReturn(new WorkspaceJobStatusService.Shown(JobStatus.waitingApproval, date));

        init.initWorkspaceStatus();

        assertEquals(JobStatus.waitingApproval, workspace.getLastJobStatus());
        assertEquals(date, workspace.getLastJobDate());
        verify(workspaceRepository).updateLastJobStatus(workspace.getId(), JobStatus.waitingApproval, date);
    }

    @Test
    void aWorkspaceThatIsAlreadyRightIsNotWritten() {
        Job job = lastJob();
        Date date = new Date(1_000_000_000L);
        job.setCreatedDate(date);
        workspace.setLastJobStatus(JobStatus.waitingApproval);
        workspace.setLastJobDate(date);
        when(workspaceJobStatusService.shownFor(eq(job), any()))
                .thenReturn(new WorkspaceJobStatusService.Shown(JobStatus.waitingApproval, new Date(date.getTime())));

        init.initWorkspaceStatus();

        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
    }

    @Test
    void aWorkspaceWithoutJobsThatShowsAStatusIsMarkedNeverExecuted() {
        workspace.setLastJobStatus(JobStatus.completed);
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.empty());

        init.initWorkspaceStatus();
        assertEquals(JobStatus.NeverExecuted, workspace.getLastJobStatus());
        verify(workspaceRepository).updateLastJobStatus(workspace.getId(), JobStatus.NeverExecuted,
                workspace.getLastJobDate());
    }

    @Test
    void aWorkspaceWithoutJobsThatIsAlreadyMarkedIsNotWritten() {
        workspace.setLastJobStatus(JobStatus.NeverExecuted);
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.empty());

        init.initWorkspaceStatus();

        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
    }

    @Test
    void aRestartKeepsTheDateOfTheLatestFinishedRun() {
        init = new InitWorkspaceStatus(organizationRepository, workspaceRepository, jobRepository,
                new WorkspaceJobStatusService(jobRepository, workspaceRepository));
        Job job = new Job();
        job.setId(5);
        job.setStatus(JobStatus.completed);
        job.setWorkspace(workspace);
        job.setCreatedDate(new Date(1_000_000_000L));
        job.setUpdatedDate(new Date(1_000_000_005L));
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(job));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any())).thenReturn(Optional.empty());
        workspace.setLastJobStatus(JobStatus.completed);
        workspace.setLastJobDate(new Date(1_000_000_010L));

        init.initWorkspaceStatus();

        assertEquals(new Date(1_000_000_010L), workspace.getLastJobDate());
        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
    }

    @Test
    void aRestartDatesAWrongStatusWithTheRunsOwnDate() {
        init = new InitWorkspaceStatus(organizationRepository, workspaceRepository, jobRepository,
                new WorkspaceJobStatusService(jobRepository, workspaceRepository));
        Job job = new Job();
        job.setId(5);
        job.setStatus(JobStatus.failed);
        job.setWorkspace(workspace);
        job.setUpdatedDate(new Date(2_000_000_000L));
        when(jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)).thenReturn(Optional.of(job));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any())).thenReturn(Optional.empty());
        workspace.setLastJobStatus(JobStatus.running);
        workspace.setLastJobDate(null);

        init.initWorkspaceStatus();

        assertEquals(JobStatus.failed, workspace.getLastJobStatus());
        assertEquals(new Date(2_000_000_000L), workspace.getLastJobDate());
        verify(workspaceRepository).updateLastJobStatus(workspace.getId(), JobStatus.failed, new Date(2_000_000_000L));
    }
}
