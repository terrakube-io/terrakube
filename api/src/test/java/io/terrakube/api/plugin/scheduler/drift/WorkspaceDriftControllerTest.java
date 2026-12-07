package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftControllerTest {

    private WorkspaceRepository workspaceRepository;
    private JobRepository jobRepository;
    private WorkspaceDriftDispatchService dispatchService;
    private WorkspaceDriftController controller;
    private Organization org;
    private Workspace workspace;
    private Authentication auth;

    @BeforeEach
    void setUp() {
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        jobRepository = Mockito.mock(JobRepository.class);
        dispatchService = Mockito.mock(WorkspaceDriftDispatchService.class);
        controller = new WorkspaceDriftController(workspaceRepository, jobRepository, dispatchService);

        org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("infra");
        workspace.setOrganization(org);
        workspace.setExecutionMode(ExecutionMode.remote);

        auth = Mockito.mock(Authentication.class);
        when(auth.getName()).thenReturn("alice@example.com");
    }

    @Test
    void triggersOnDemandDriftCheckAndReturnsAccepted() {
        Job job = new Job();
        job.setId(555);
        job.setStatus(JobStatus.pending);

        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(dispatchService.dispatchDriftCheck(workspace, "alice@example.com")).thenReturn(job);

        ResponseEntity<?> response = controller.triggerDriftCheck(
                org.getId().toString(), workspace.getId().toString(), auth);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).isEqualTo(Map.of("jobId", "555", "status", "pending"));
    }

    @Test
    void rejectsLockedLocalOrActiveJobWorkspaces() {
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));

        workspace.setLocked(true);
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        workspace.setLocked(false);
        workspace.setExecutionMode(ExecutionMode.local);
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        workspace.setExecutionMode(ExecutionMode.remote);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of(10));
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }
}
