package io.terrakube.api.plugin.scheduler.job.tcl;

import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import io.terrakube.api.helpers.FailUnkownMethod;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Command;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.template.Template;

@ExtendWith(MockitoExtension.class)
public class TclServiceTest {

    JobRepository jobRepository;
    StepRepository stepRepository;
    TemplateRepository templateRepository;
    VcsRepository vcsRepository;

    @BeforeEach
    public void setup() {
        jobRepository = mock(JobRepository.class, new FailUnkownMethod<JobRepository>());
        stepRepository = mock(StepRepository.class, new FailUnkownMethod<StepRepository>());
        templateRepository = mock(TemplateRepository.class, new FailUnkownMethod<TemplateRepository>());
        vcsRepository = mock(VcsRepository.class, new FailUnkownMethod<VcsRepository>());
    }

    private TclService subject() {
        return new TclService(Vcs::getAccessToken, jobRepository, mock(JobOutcomeMetrics.class), stepRepository, templateRepository, vcsRepository);
    }

    private String encodeYaml(String yaml) {
        return Base64.getEncoder().encodeToString(yaml.getBytes());
    }

    private Template templateWithTcl(String tcl) {
        Template template = new Template();
        template.setId(UUID.randomUUID());
        template.setTcl(tcl);
        return template;
    }

    private TclService.Destroys destroys(String yaml) {
        UUID templateId = UUID.randomUUID();
        doReturn(java.util.Optional.of(templateWithTcl(encodeYaml(yaml)))).when(templateRepository).findById(templateId);
        return subject().templateDestroys(templateId.toString());
    }

    @Test
    public void templateDestroys_aDestroyStepWithNothingBeforeItDestroysWithoutApproval() {
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL,
                destroys("flow:\n  - type: terraformDestroy\n    step: 100\n"));
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL,
                destroys("flow:\n  - type: terraformPlan\n    step: 100\n  - type: terraformDestroy\n    step: 200\n"));
    }

    @Test
    public void templateDestroys_anApprovalBeforeTheDestroyGatesIt() {
        Assertions.assertEquals(TclService.Destroys.AFTER_APPROVAL, destroys(
                "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    step: 150\n"
                        + "  - type: terraformDestroy\n    step: 200\n"));
        // The steps are ordered by their step number, not by where they are written.
        Assertions.assertEquals(TclService.Destroys.AFTER_APPROVAL, destroys(
                "flow:\n  - type: terraformDestroy\n    step: 200\n  - type: approval\n    step: 150\n"));
    }

    @Test
    public void templateDestroys_anApplyAfterAPlanOfADestroyIsADestroy() {
        // The built-in destroy template of the Terraform CLI.
        Assertions.assertEquals(TclService.Destroys.AFTER_APPROVAL, destroys(
                "flow:\n  - type: terraformPlanDestroy\n    step: 100\n  - type: approval\n    step: 150\n"
                        + "  - type: terraformApply\n    step: 200\n"));
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL, destroys(
                "flow:\n  - type: terraformPlanDestroy\n    step: 100\n  - type: terraformApply\n    step: 200\n"));
    }

    @Test
    public void templateDestroys_aPlanOrAnApplyAloneDoesNotDestroy() {
        Assertions.assertEquals(TclService.Destroys.NO, destroys("flow:\n  - type: terraformPlanDestroy\n    step: 100\n"));
        Assertions.assertEquals(TclService.Destroys.NO, destroys(
                "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    step: 150\n  - type: terraformApply\n    step: 200\n"));
    }

    private boolean appliesWithoutApproval(String yaml) {
        UUID templateId = UUID.randomUUID();
        doReturn(java.util.Optional.of(templateWithTcl(encodeYaml(yaml)))).when(templateRepository).findById(templateId);
        return subject().appliesWithoutApproval(templateId.toString());
    }

    @Test
    public void appliesWithoutApproval_isTrueOnlyForAnApplyWithNoApprovalInFrontOfIt() {
        Assertions.assertTrue(appliesWithoutApproval(
                "flow:\n  - type: terraformPlan\n    step: 100\n  - type: terraformApply\n    step: 200\n"));
        Assertions.assertFalse(appliesWithoutApproval(
                "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    step: 150\n  - type: terraformApply\n    step: 200\n"));
        // The steps are ordered by their step number, not by where they are written.
        Assertions.assertFalse(appliesWithoutApproval(
                "flow:\n  - type: terraformApply\n    step: 200\n  - type: approval\n    step: 150\n"));
        Assertions.assertFalse(appliesWithoutApproval("flow:\n  - type: terraformPlan\n    step: 100\n"));
    }

    @Test
    public void appliesWithoutApproval_anApplyOfADestroyPlanIsADestroyNotAnApply() {
        Assertions.assertFalse(appliesWithoutApproval(
                "flow:\n  - type: terraformPlanDestroy\n    step: 100\n  - type: terraformApply\n    step: 200\n"));
        Assertions.assertFalse(appliesWithoutApproval("flow:\n  - type: terraformDestroy\n    step: 100\n"));
    }

    @Test
    public void appliesWithoutApproval_failsClosedWhenTheTemplateCannotBeRead() {
        Assertions.assertTrue(subject().appliesWithoutApproval("not-a-uuid"));
        UUID missing = UUID.randomUUID();
        doReturn(java.util.Optional.empty()).when(templateRepository).findById(missing);
        Assertions.assertTrue(subject().appliesWithoutApproval(missing.toString()));
        // A job a user creates without a template reference has no flow to run (Job.tcl is not exposed over the API).
        Assertions.assertFalse(subject().appliesWithoutApproval(null));
        Assertions.assertFalse(subject().appliesWithoutApproval(""));
        Assertions.assertFalse(subject().appliesWithoutApproval("  "));
    }

    @Test
    public void templateDestroys_failsClosedWhenTheTemplateCannotBeRead() {
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL, subject().templateDestroys("not-a-uuid"));
        UUID missing = UUID.randomUUID();
        doReturn(java.util.Optional.empty()).when(templateRepository).findById(missing);
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL, subject().templateDestroys(missing.toString()));
        // A job a user creates without a template reference has no flow to run (Job.tcl is not exposed over the API).
        Assertions.assertEquals(TclService.Destroys.NO, subject().templateDestroys(null));
        Assertions.assertEquals(TclService.Destroys.NO, subject().templateDestroys(""));
        Assertions.assertEquals(TclService.Destroys.NO, subject().templateDestroys("  "));
    }

    @Test
    public void templateDestroys_anApprovalAnywhereBeforeTheDestroyGatesIt() {
        // The approval pauses the whole job, and approving a job that destroys needs the destroy right (see
        // JobApprovalHook), so an earlier approval is enough even when it came after an apply.
        Assertions.assertEquals(TclService.Destroys.AFTER_APPROVAL, destroys(
                "flow:\n  - type: terraformPlan\n    step: 100\n  - type: approval\n    step: 150\n"
                        + "  - type: terraformApply\n    step: 200\n  - type: terraformDestroy\n    step: 300\n"));
    }

    @Test
    public void templateDestroys_anApplyAfterAPlanOfADestroyStaysADestroyEvenAfterAnotherPlan() {
        // The more cautious reading: it asks for the destroy right, it never asks for less.
        Assertions.assertEquals(TclService.Destroys.WITHOUT_APPROVAL, destroys(
                "flow:\n  - type: terraformPlanDestroy\n    step: 100\n  - type: terraformPlan\n    step: 150\n"
                        + "  - type: terraformApply\n    step: 200\n"));
        Assertions.assertFalse(appliesWithoutApproval(
                "flow:\n  - type: terraformPlanDestroy\n    step: 100\n  - type: terraformPlan\n    step: 150\n"
                        + "  - type: terraformApply\n    step: 200\n"));
    }

    @Test
    public void isTemplatePlanOnly_withOnlyTerraformPlan_returnsTrue() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertTrue(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withOnlyTerraformPlanDestroy_returnsTrue() {
        String yaml = """
            flow:
              - type: terraformPlanDestroy
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertTrue(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withBothPlanTypes_returnsTrue() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
              - type: terraformPlanDestroy
                step: 200
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertTrue(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withTerraformApply_returnsFalse() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
              - type: terraformApply
                step: 200
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertFalse(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withApproval_returnsFalse() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
              - type: approval
                step: 200
                team: TEAM
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertFalse(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withCustomScripts_returnsFalse() {
        String yaml = """
            flow:
              - type: customScripts
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertFalse(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withTerraformDestroy_returnsFalse() {
        String yaml = """
            flow:
              - type: terraformDestroy
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);

        Assertions.assertFalse(subject().isTemplatePlanOnly(templateId.toString()));
    }

    @Test
    public void isTemplatePlanOnly_withNullTemplateId_returnsFalse() {
        Assertions.assertFalse(subject().isTemplatePlanOnly(null));
    }

    @Test
    public void isTemplatePlanOnly_withEmptyTemplateId_returnsFalse() {
        Assertions.assertFalse(subject().isTemplatePlanOnly(""));
    }

    @Test
    public void getFlowTypeForStep_returnsCorrectFlowType() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
              - type: approval
                step: 200
              - type: terraformApply
                step: 300
            """;

        Step step = new Step();
        step.setId(UUID.randomUUID());
        step.setStatus(JobStatus.pending);

        Job job = new Job();
        job.setId(1);
        job.setTcl(encodeYaml(yaml));
        job.setStep(Collections.singletonList(step));

        TclService tclService = subject();

        Assertions.assertEquals("terraformPlan", tclService.getFlowTypeForStep(job, 100));
        Assertions.assertEquals("approval", tclService.getFlowTypeForStep(job, 200));
        Assertions.assertEquals("terraformApply", tclService.getFlowTypeForStep(job, 300));
    }

    @Test
    public void getFlowTypeForStep_withNonExistentStep_returnsNull() {
        String yaml = """
            flow:
              - type: terraformPlan
                step: 100
            """;

        Job job = new Job();
        job.setId(1);
        job.setTcl(encodeYaml(yaml));

        Assertions.assertNull(subject().getFlowTypeForStep(job, 999));
    }

    @Test
    public void getFlowTypeForStep_withNullTcl_returnsNull() {
        Job job = new Job();
        job.setId(1);
        job.setTcl(null);

        Assertions.assertNull(subject().getFlowTypeForStep(job, 100));
    }

    @Test
    public void getNextFlow_parsesOnRejectCommandsOnApprovalStep() {
        String yaml = """
            flow:
              - type: approval
                step: 150
                team: TERRAKUBE_ADMIN
                onReject:
                  - runtime: BASH
                    priority: 100
                    after: true
                    script: "echo rejected"
            """;

        Step step = new Step();
        step.setId(UUID.randomUUID());
        step.setStepNumber(150);
        step.setStatus(JobStatus.pending);

        Job job = new Job();
        job.setId(4711);
        job.setTcl(encodeYaml(yaml));

        doReturn(List.of(step)).when(stepRepository).findByJobId(4711);

        Flow flow = subject().getNextFlow(job);

        Assertions.assertEquals("approval", flow.getType());
        Assertions.assertNotNull(flow.getOnReject());
        Assertions.assertEquals(1, flow.getOnReject().size());
        Command command = flow.getOnReject().get(0);
        Assertions.assertEquals("BASH", command.getRuntime());
        Assertions.assertEquals(100, command.getPriority());
        Assertions.assertTrue(command.isAfter());
        Assertions.assertEquals("echo rejected", command.getScript());
    }

    @Test
    public void initJobConfiguration_locksJobBeforeCreatingSteps_soAConcurrentCallSeesThemAlreadyCreated() {
        String yaml = """
            flow:
              - type: terraformPlan
                name: Plan
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        Template template = templateWithTcl(encodeYaml(yaml));

        Job job = new Job();
        job.setId(42);
        job.setTemplateReference(templateId.toString());

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);
        doReturn(job).when(jobRepository).lockForUpdate(42);
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(42);
        doReturn(job).when(jobRepository).getReferenceById(42);
        doReturn(job).when(jobRepository).save(job);
        doAnswer(invocation -> invocation.getArgument(0)).when(stepRepository).save(any(Step.class));

        subject().initJobConfiguration(job);

        // The lock must be acquired before the "does this job already have steps" check -
        // otherwise two overlapping callers (see JobRepository.lockForUpdate) can both observe
        // an empty step list and both create the template's steps, duplicating every step.
        InOrder order = Mockito.inOrder(jobRepository, stepRepository);
        order.verify(jobRepository).lockForUpdate(42);
        order.verify(stepRepository).findByJobId(42);
        order.verify(stepRepository).save(org.mockito.ArgumentMatchers.any(Step.class));
    }

    @Test
    public void initJobConfiguration_skipsStepCreation_whenStepsAlreadyExist() {
        Job job = new Job();
        job.setId(42);
        job.setTemplateReference(UUID.randomUUID().toString());

        doReturn(job).when(jobRepository).lockForUpdate(42);
        doReturn(Collections.singletonList(new Step())).when(stepRepository).findByJobId(42);

        Job result = subject().initJobConfiguration(job);

        Assertions.assertSame(job, result);
        Mockito.verify(stepRepository, Mockito.never()).save(org.mockito.ArgumentMatchers.any(Step.class));
        Mockito.verify(templateRepository, Mockito.never()).findById(org.mockito.ArgumentMatchers.any(UUID.class));
    }

    @Test
    public void initJobConfiguration_withMatchingOrganizationTemplate_succeeds() {
        String yaml = """
            flow:
              - type: terraformPlan
                name: Plan
                step: 100
            """;
        UUID templateId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        io.terrakube.api.rs.Organization org = new io.terrakube.api.rs.Organization();
        org.setId(orgId);

        Template template = templateWithTcl(encodeYaml(yaml));
        template.setOrganization(org);

        Job job = new Job();
        job.setId(43);
        job.setOrganization(org);
        job.setTemplateReference(templateId.toString());

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);
        doReturn(job).when(jobRepository).lockForUpdate(43);
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(43);
        doReturn(job).when(jobRepository).getReferenceById(43);
        doReturn(job).when(jobRepository).save(job);
        doAnswer(invocation -> invocation.getArgument(0)).when(stepRepository).save(any(Step.class));

        Job result = subject().initJobConfiguration(job);
        Assertions.assertNotNull(result);
    }

    @Test
    public void initJobConfiguration_withMismatchedOrganizationTemplate_marksJobFailed() {
        UUID templateId = UUID.randomUUID();
        UUID orgAId = UUID.randomUUID();
        UUID orgBId = UUID.randomUUID();

        io.terrakube.api.rs.Organization orgA = new io.terrakube.api.rs.Organization();
        orgA.setId(orgAId);

        io.terrakube.api.rs.Organization orgB = new io.terrakube.api.rs.Organization();
        orgB.setId(orgBId);

        Template template = templateWithTcl(encodeYaml("flow: []"));
        template.setOrganization(orgB);

        Job job = new Job();
        job.setId(44);
        job.setOrganization(orgA);
        job.setTemplateReference(templateId.toString());

        doReturn(java.util.Optional.of(template)).when(templateRepository).findById(templateId);
        doReturn(job).when(jobRepository).lockForUpdate(44);
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(44);
        doReturn(job).when(jobRepository).save(job);

        Job result = subject().initJobConfiguration(job);
        Assertions.assertEquals(JobStatus.failed, result.getStatus());
        Mockito.verify(jobRepository).save(job);
        Mockito.verify(stepRepository, Mockito.never()).save(any(Step.class));
    }

    @Test
    public void initJobConfiguration_withNonExistentTemplate_marksJobFailed() {
        UUID templateId = UUID.randomUUID();
        Job job = new Job();
        job.setId(45);
        job.setTemplateReference(templateId.toString());

        doReturn(java.util.Optional.empty()).when(templateRepository).findById(templateId);
        doReturn(job).when(jobRepository).lockForUpdate(45);
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(45);
        doReturn(job).when(jobRepository).save(job);

        Job result = subject().initJobConfiguration(job);
        Assertions.assertEquals(JobStatus.failed, result.getStatus());
        Mockito.verify(jobRepository).save(job);
        Mockito.verify(stepRepository, Mockito.never()).save(any(Step.class));
    }

    @Test
    void onlyAFlowOfPlainPlansIsADriftCheck() {
        java.util.function.Function<String, String> encoded = yaml -> java.util.Base64.getEncoder()
                .encodeToString(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        org.junit.jupiter.api.Assertions.assertTrue(TclService.isDriftCheckFlow(encoded.apply("flow:\n- type: terraformPlan\n  step: 100\n")));
        // A plan of a destroy lists every resource as a delete, so neither it nor a flow that has one is a check.
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(encoded.apply("flow:\n- type: terraformPlanDestroy\n  step: 100\n")));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(encoded.apply("flow:\n- type: terraformPlan\n  step: 100\n- type: terraformPlanDestroy\n  step: 200\n")));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(encoded.apply("flow:\n- type: terraformPlan\n  step: 100\n- type: terraformApply\n  step: 200\n")));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(encoded.apply("flow: []\n")));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow("not base64 %%%"));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(null));
        org.junit.jupiter.api.Assertions.assertFalse(TclService.isDriftCheckFlow(""));
    }

    @Test
    void unavailableImportRetainsThePendingStepAndReconnectReason() {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(io.terrakube.api.rs.vcs.VcsType.GITLAB);
        vcs.setOrganization(new io.terrakube.api.rs.Organization());
        vcs.getOrganization().setId(UUID.randomUUID());
        doReturn(java.util.Optional.of(vcs)).when(vcsRepository).findById(vcs.getId());
        Step pending = new Step();
        pending.setId(UUID.randomUUID());
        pending.setStepNumber(100);
        pending.setStatus(JobStatus.pending);
        Job job = new Job();
        job.setId(90);
        job.setOrganization(vcs.getOrganization());
        job.setTcl(encodeYaml("""
                flow:
                  - type: customScripts
                    step: 100
                    importCommands:
                      repository: https://gitlab.example.org/org/commands.git
                      branch: main
                      folder: /
                      vcsId: %s
                """.formatted(vcs.getId())));
        doReturn(List.of(pending)).when(stepRepository).findByJobId(90);
        var service = new TclService(v -> { throw new OAuthUnavailableException(true); },
                jobRepository, mock(JobOutcomeMetrics.class), stepRepository, templateRepository, vcsRepository);
        vcs.setEndpoint("https://another.example.org");
        var rejected = Assertions.assertThrows(IllegalStateException.class, () -> service.getNextFlow(job));
        Assertions.assertTrue(rejected.getMessage().contains("VCS connection origin"));
        vcs.setEndpoint("https://gitlab.example.org");
        var error = Assertions.assertThrows(TclService.ImportTokenException.class, () -> service.getNextFlow(job));
        Assertions.assertEquals(pending.getId().toString(), error.stepId);
        Assertions.assertTrue(error.getCause().requiresReconnect());
    }

    @Test
    void getNextFlowRejectsForeignOrgOrMissingImportVcs() {
        UUID foreignVcsId = UUID.randomUUID();
        UUID missingVcsId = UUID.randomUUID();

        io.terrakube.api.rs.Organization orgA = new io.terrakube.api.rs.Organization();
        orgA.setId(UUID.randomUUID());
        io.terrakube.api.rs.Organization orgB = new io.terrakube.api.rs.Organization();
        orgB.setId(UUID.randomUUID());

        io.terrakube.api.rs.vcs.Vcs foreignVcs = new io.terrakube.api.rs.vcs.Vcs();
        foreignVcs.setId(foreignVcsId);
        foreignVcs.setOrganization(orgB);

        doReturn(java.util.Optional.of(foreignVcs)).when(vcsRepository).findById(foreignVcsId);
        doReturn(java.util.Optional.empty()).when(vcsRepository).findById(missingVcsId);

        Step pending = new Step();
        pending.setId(UUID.randomUUID());
        pending.setStepNumber(100);
        pending.setStatus(JobStatus.pending);

        Job foreignJob = new Job();
        foreignJob.setId(90);
        foreignJob.setOrganization(orgA);
        foreignJob.setTcl(encodeYaml(
                "flow:\n"
                        + "  - type: customScripts\n"
                        + "    step: 100\n"
                        + "    importCommands:\n"
                        + "      repository: https://github.com/acme/commands.git\n"
                        + "      branch: main\n"
                        + "      folder: /\n"
                        + "      vcsId: " + foreignVcsId + "\n"));
        doReturn(List.of(pending)).when(stepRepository).findByJobId(90);

        IllegalStateException foreignEx = Assertions.assertThrows(IllegalStateException.class,
                () -> subject().getNextFlow(foreignJob));
        Assertions.assertEquals("VCS for template import does not belong to the job organization", foreignEx.getMessage());

        Job missingJob = new Job();
        missingJob.setId(91);
        missingJob.setOrganization(orgA);
        missingJob.setTcl(encodeYaml(
                "flow:\n"
                        + "  - type: customScripts\n"
                        + "    step: 100\n"
                        + "    importCommands:\n"
                        + "      repository: https://github.com/acme/commands.git\n"
                        + "      branch: main\n"
                        + "      folder: /\n"
                        + "      vcsId: " + missingVcsId + "\n"));
        doReturn(List.of(pending)).when(stepRepository).findByJobId(91);

        IllegalStateException missingEx = Assertions.assertThrows(IllegalStateException.class,
                () -> subject().getNextFlow(missingJob));
        Assertions.assertEquals("VCS for template import does not belong to the job organization", missingEx.getMessage());
    }
}
