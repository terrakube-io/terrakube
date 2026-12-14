package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftJobWriterTest {

    private JobCreationWriter jobCreationWriter;
    private WorkspaceRepository workspaceRepository;
    private JobRepository jobRepository;
    private WorkspaceDriftJobWriter writer;
    private Workspace workspace;

    @BeforeEach
    void setUp() {
        jobCreationWriter = Mockito.mock(JobCreationWriter.class);
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        jobRepository = Mockito.mock(JobRepository.class);
        writer = new WorkspaceDriftJobWriter(jobCreationWriter, workspaceRepository, jobRepository, 12);

        Organization org = new Organization();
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

        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString())).thenReturn(List.of());
        when(jobCreationWriter.create(any(Job.class))).thenAnswer(inv -> {
            Job j = inv.getArgument(0);
            j.setId(77);
            return j;
        });
    }

    @Test
    void persistsDriftCheckViaJobCreationWriterWithLocksAndDriftPlanTcl() {
        Optional<Job> saved = writer.persistDriftCheckJob(workspace, "alice");

        assertThat(saved).isPresent();
        verify(jobCreationWriter).lock(any(Job.class));
        ArgumentCaptor<Job> captor = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).create(captor.capture());
        Job created = captor.getValue();
        assertThat(created.getVia()).isEqualTo(JobVia.WORKSPACE_DRIFT.getValue());
        String decodedTcl = new String(Base64.getDecoder().decode(created.getTcl()), StandardCharsets.UTF_8);
        assertThat(decodedTcl).contains("terraformPlan").doesNotContain("terraformApply");
    }

    @Test
    void skipsWhenWorkspaceBecomesLockedAfterAcquiringCreationLock() {
        Workspace lockedCopy = new Workspace();
        lockedCopy.setId(workspace.getId());
        lockedCopy.setName(workspace.getName());
        lockedCopy.setOrganization(workspace.getOrganization());
        lockedCopy.setExecutionMode(ExecutionMode.remote);
        lockedCopy.setLocked(true);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(lockedCopy));

        Optional<Job> saved = writer.persistDriftCheckJob(workspace, "alice");

        assertThat(saved).isEmpty();
        verify(jobCreationWriter).lock(any(Job.class));
        verify(jobCreationWriter, never()).create(any(Job.class));
    }

    @Test
    void choosesApprovalFlowWhenRequireApproveToApplyIsTrueAndUsesRemediateVia() {
        workspace.setRequireApproveToApply(true);
        writer.persistAutoRemediateJob(workspace, 44);

        ArgumentCaptor<Job> approvalCaptor = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).create(approvalCaptor.capture());
        Job withApproval = approvalCaptor.getValue();
        assertThat(withApproval.getVia()).isEqualTo(JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        assertThat(withApproval.getTriggeredByJobId()).isEqualTo(44);
        String approvalTcl = new String(Base64.getDecoder().decode(withApproval.getTcl()), StandardCharsets.UTF_8);
        assertThat(approvalTcl).contains("terraformPlan", "approval", "terraformApply");

        Mockito.reset(jobCreationWriter);
        when(jobCreationWriter.create(any(Job.class))).thenAnswer(inv -> inv.getArgument(0));
        workspace.setRequireApproveToApply(false);
        writer.persistAutoRemediateJob(workspace, 45);

        ArgumentCaptor<Job> applyCaptor = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).create(applyCaptor.capture());
        String applyTcl = new String(Base64.getDecoder().decode(applyCaptor.getValue().getTcl()), StandardCharsets.UTF_8);
        assertThat(applyTcl).contains("terraformPlan", "terraformApply").doesNotContain("approval");
    }
}
