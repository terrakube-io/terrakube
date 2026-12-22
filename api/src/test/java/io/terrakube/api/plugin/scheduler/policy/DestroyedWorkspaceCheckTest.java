package io.terrakube.api.plugin.scheduler.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DestroyedWorkspaceCheckTest {
    @Test void onlySkipConfirmedEmptyStateAfterApply() {
        var steps = mock(StepRepository.class);
        var storage = mock(StorageTypeService.class);
        var tcl = mock(TclService.class);
        var check = new DestroyedWorkspaceCheck(steps, tcl, storage, new ObjectMapper());
        var workspace = mock(Workspace.class, RETURNS_DEEP_STUBS);
        when(workspace.getId()).thenReturn(UUID.randomUUID());
        when(workspace.getOrganization().getId()).thenReturn(UUID.randomUUID());
        var job = new Job();
        job.setTcl("flow");
        job.setId(10);
        var plan = new Step();
        plan.setStatus(JobStatus.completed);
        plan.setStepNumber(1);
        when(tcl.getFlowTypeForStep(job, 1)).thenReturn("terraformPlanDestroy");
        when(steps.findByJobId(10)).thenReturn(List.of(plan));
        assertFalse(check.isEmptyAfterDestroy(workspace, job));
        verifyNoInteractions(storage);

        var apply = new Step();
        apply.setStatus(JobStatus.completed);
        apply.setStepNumber(2);
        when(tcl.getFlowTypeForStep(job, 2)).thenReturn("terraformApply");
        when(steps.findByJobId(10)).thenReturn(List.of(apply, plan));
        when(storage.getCurrentTerraformState(anyString(), anyString()))
                .thenReturn("{\"version\":4,\"resources\":[]}".getBytes(),
                        "{\"version\":4,\"resources\":[{}]}".getBytes(), "{}".getBytes(), "bad".getBytes(), null)
                .thenThrow(new IllegalStateException());
        assertTrue(check.isEmptyAfterDestroy(workspace, job));
        for (int i = 0; i < 5; i++) assertFalse(check.isEmptyAfterDestroy(workspace, job));
        var manual = new Job();
        var sourceId = UUID.randomUUID();
        manual.setEvaluationSourceStep(sourceId.toString());
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.completed);
        plan.setJob(job);
        when(steps.findById(sourceId)).thenReturn(java.util.Optional.of(plan));
        doReturn("{\"version\":4,\"resources\":[]}".getBytes()).when(storage)
                .getCurrentTerraformState(anyString(), anyString());
        assertTrue(check.isEmptyAfterDestroy(workspace, manual));
        when(tcl.getFlowTypeForStep(job, 1)).thenReturn("terraformPlan");
        clearInvocations(storage);
        assertFalse(check.isEmptyAfterDestroy(workspace, job));
        verifyNoInteractions(storage);
    }
}
