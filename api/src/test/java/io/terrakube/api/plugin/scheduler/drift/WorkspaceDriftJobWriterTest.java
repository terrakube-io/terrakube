package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.model.PolicyContext;
import io.terrakube.api.plugin.policy.PolicyResolutionService;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceDriftJobWriterTest {

    private JobCreationWriter jobCreationWriter;
    private WorkspaceRepository workspaceRepository;
    private JobRepository jobRepository;
    private TemplateRepository templateRepository;
    private WorkspaceDriftJobWriter writer;
    private Workspace workspace;
    private final DriftCheckAdmission admission = mock(DriftCheckAdmission.class);
    private final PolicyResolutionService policies = mock(PolicyResolutionService.class);

    @BeforeEach
    void setUp() {
        jobCreationWriter = mock(JobCreationWriter.class);
        workspaceRepository = mock(WorkspaceRepository.class);
        jobRepository = mock(JobRepository.class);
        templateRepository = mock(TemplateRepository.class);
        writer = new WorkspaceDriftJobWriter(
                jobCreationWriter, workspaceRepository, jobRepository, templateRepository, policies, admission, 12);
        when(admission.hasCapacityUnderLock()).thenReturn(true);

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
    void returnsEmptyWhenLockFailsOnSoftDeletedWorkspace() {
        doThrow(new IllegalArgumentException("The job workspace does not exist"))
                .when(jobCreationWriter).lock(any(Job.class));

        Optional<Job> saved = writer.persistDriftCheckJob(workspace, "alice");

        assertThat(saved).isEmpty();
        verify(jobCreationWriter, never()).create(any(Job.class));
    }

    @Test
    void skipsDriftCheckWhenAnotherWorkerTookTheLastSlot() {
        when(admission.hasCapacityUnderLock()).thenReturn(false);
        assertThat(writer.persistDriftCheckJob(workspace, "alice")).isEmpty();
        verify(jobCreationWriter, never()).create(any());
    }

    @ParameterizedTest
    @CsvSource({"43, clean", "43, drifted", "42, clean", ", drifted", "42, "})
    void ignoresSupersededOrMissingDriftUnderLock(Integer latestId, String status) {
        workspace.setDriftJobId(42);
        workspace.setDriftStatus("drifted");
        Workspace current = new Workspace();
        current.setId(workspace.getId());
        current.setOrganization(workspace.getOrganization());
        current.setExecutionMode(ExecutionMode.remote);
        current.setDriftDetectionEnabled(true);
        current.setDriftAutoRemediate(true);
        current.setDriftJobId(latestId);
        current.setDriftStatus(status);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(current));

        assertThat(writer.persistAutoRemediateJob(workspace, 42)).isEmpty();
        verify(jobCreationWriter).lock(any());
        verify(jobCreationWriter, never()).create(any());
    }

    @Test
    void usesDefaultTemplateWithApprovalTeamWhenRequireApproveIsTrueAndFallsBackWhenFalse() {
        workspace.setDriftJobId(44);
        workspace.setDriftStatus("drifted");
        workspace.setRequireApproveToApply(true);
        // Without a defaultTemplate containing an approval team, remediation is skipped safely.
        assertThat(writer.persistAutoRemediateJob(workspace, 44)).isEmpty();
        verify(jobCreationWriter, never()).create(any(Job.class));

        UUID templateId = UUID.randomUUID();
        Template approvedTemplate = new Template();
        approvedTemplate.setId(templateId);
        approvedTemplate.setOrganization(workspace.getOrganization());
        String approvedTcl = "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    team: ops\n    step: 150\n  - type: terraformApply\n    step: 200\n";
        approvedTemplate.setTcl(Base64.getEncoder().encodeToString(approvedTcl.getBytes(StandardCharsets.UTF_8)));
        when(templateRepository.findById(templateId)).thenReturn(Optional.of(approvedTemplate));
        workspace.setDefaultTemplate(templateId.toString());

        Optional<Job> savedWithTemplate = writer.persistAutoRemediateJob(workspace, 44);
        assertThat(savedWithTemplate).isPresent();
        ArgumentCaptor<Job> approvalCaptor = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).create(approvalCaptor.capture());
        Job withApproval = approvalCaptor.getValue();
        assertThat(withApproval.getVia()).isEqualTo(JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue());
        assertThat(withApproval.getTriggeredByJobId()).isEqualTo(44);
        assertThat(withApproval.getTemplateReference()).isNull();
        assertThat(withApproval.getTcl()).isEqualTo(approvedTemplate.getTcl());

        reset(jobCreationWriter);
        when(jobCreationWriter.create(any(Job.class))).thenAnswer(inv -> inv.getArgument(0));
        workspace.setRequireApproveToApply(false);
        workspace.setDefaultTemplate(null);
        workspace.setDriftJobId(45);
        writer.persistAutoRemediateJob(workspace, 45);

        ArgumentCaptor<Job> applyCaptor = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).create(applyCaptor.capture());
        String applyTcl = new String(Base64.getDecoder().decode(applyCaptor.getValue().getTcl()), StandardCharsets.UTF_8);
        assertThat(applyTcl).contains("terraformPlan", "terraformApply", "requireSavedPlan: true").doesNotContain("approval");
    }

    @Test
    void policyProtectedWorkspaceCannotFallBackToAnUnattendedApply() {
        workspace.setDriftJobId(42);
        workspace.setDriftStatus("drifted");
        when(policies.resolvePoliciesForJob(any())).thenReturn(List.of(PolicyContext.builder().enforcementLevel("hard_mandatory").build()));
        assertThat(writer.persistAutoRemediateJob(workspace, 42)).isEmpty();
        verify(jobCreationWriter, never()).create(any());
    }

    @ParameterizedTest
    @CsvSource({"2, 3, true", "3, 2, false"})
    void remediationRequiresPoliciesBeforeTeamApproval(int policyStep, int approvalStep, boolean valid) {
        String yaml = """
                flow:
                  - type: terraformPlan
                    step: 1
                  - type: policyEvaluation
                    step: %d
                  - type: approval
                    team: ops
                    step: %d
                  - type: terraformApply
                    step: 4
                """.formatted(policyStep, approvalStep);
        String tcl = Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8));
        assertThat(TclService.isValidAutoRemediateFlow(tcl, true)).isEqualTo(valid);
    }

    @Test
    void rejectsUnsafeOrIncompleteTemplates() {
        for (String steps : List.of("terraformDestroy", "terraformPlanDestroy,terraformApply", "terraformApply",
                "terraformPlan,disableWorkspace", "terraformPlan,customScripts,terraformApply",
                "terraformPlan,policyEvaluation", "terraformPlan,terraformApply,terraformDestroy",
                "terraformPlan,terraformPlan,terraformApply", "terraformPlan,approval,terraformApply")) {
            StringBuilder yaml = new StringBuilder("flow:\n");
            int step = 0;
            for (String type : steps.split(",")) {
                yaml.append("  - type: ").append(type).append("\n    step: ").append(++step).append("\n");
            }
            String tcl = Base64.getEncoder().encodeToString(yaml.toString().getBytes(StandardCharsets.UTF_8));
            assertThat(TclService.isValidAutoRemediateFlow(tcl, false)).as(steps).isFalse();
        }
        assertThat(TclService.isValidAutoRemediateFlow("malformed!", false)).isFalse();
    }
}
