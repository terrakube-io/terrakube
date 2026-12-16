package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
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
    private ScheduleJobService scheduleJobService;
    private WorkspaceDriftController controller;
    private Organization org;
    private Workspace workspace;
    private Authentication auth;

    @BeforeEach
    void setUp() {
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        jobRepository = Mockito.mock(JobRepository.class);
        dispatchService = Mockito.mock(WorkspaceDriftDispatchService.class);
        scheduleJobService = Mockito.mock(ScheduleJobService.class);
        controller = new WorkspaceDriftController(
                workspaceRepository, jobRepository, dispatchService, scheduleJobService);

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

        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(dispatchService.dispatchDriftCheck(workspace, "alice@example.com")).thenReturn(Optional.of(job));

        ResponseEntity<?> response = controller.triggerDriftCheck(
                org.getId().toString(), workspace.getId().toString(), auth);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).isEqualTo(Map.of("jobId", "555", "status", "pending"));
    }

    @Test
    void rejectsLockedInheritedLocalWrongOrgOrActiveJobWorkspaces() {
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));

        workspace.setLocked(true);
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        workspace.setLocked(false);
        org.setExecutionMode(ExecutionMode.local);
        workspace.setInheritExecutionMode(true);
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        workspace.setInheritExecutionMode(false);
        org.setExecutionMode(ExecutionMode.remote);
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of(10));
        assertThat(controller.triggerDriftCheck(org.getId().toString(), workspace.getId().toString(), auth)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Wrong org returns identical generic 404 body as missing workspace
        ResponseEntity<?> wrongOrgResp = controller.triggerDriftCheck(
                UUID.randomUUID().toString(), workspace.getId().toString(), auth);
        when(workspaceRepository.findByIdWithExecutionHierarchy(any())).thenReturn(Optional.empty());
        ResponseEntity<?> missingResp = controller.triggerDriftCheck(
                org.getId().toString(), UUID.randomUUID().toString(), auth);
        assertThat(wrongOrgResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(wrongOrgResp.getBody()).isEqualTo(missingResp.getBody());

        verify(dispatchService, never()).dispatchDriftCheck(any(), any());
    }

    @Test
    void returnsConflictWhenConcurrentWriterSkipsDispatchAndResumesAutoPausedWorkspace() throws Exception {
        when(workspaceRepository.findByIdWithExecutionHierarchy(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(dispatchService.dispatchDriftCheck(workspace, "alice@example.com")).thenReturn(Optional.empty());

        ResponseEntity<?> conflictResp = controller.triggerDriftCheck(
                org.getId().toString(), workspace.getId().toString(), auth);
        assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        workspace.setDriftDetectionEnabled(true);
        workspace.setDriftScheduleMode(DriftScheduleMode.CUSTOM);
        workspace.setDriftCron("0 0 3 * * ?");
        workspace.setDriftTimezone("UTC");

        ResponseEntity<?> resumeResp = controller.resumeDriftDetection(
                org.getId().toString(), workspace.getId().toString());
        assertThat(resumeResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(workspaceRepository).resetDriftFailures(workspace.getId());
        verify(scheduleJobService).createWorkspaceDriftTrigger(
                workspace.getId().toString(), "0 0 3 * * ?", "UTC");
    }
}
