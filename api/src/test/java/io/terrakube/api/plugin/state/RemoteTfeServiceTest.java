package io.terrakube.api.plugin.state;

import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;

import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.security.audit.JobApprovalService;
import io.terrakube.api.plugin.state.model.apply.ApplyRunModel;
import io.terrakube.api.plugin.state.model.plan.PlanRunModel;
import io.terrakube.api.plugin.state.model.runs.RunsData;
import io.terrakube.api.plugin.state.model.runs.RunsModel;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.template.Template;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.ArrayList;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.project.ProjectDefaultTagService;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.JobStatusChangeService;
import io.terrakube.api.plugin.subscription.JobStatusEvent;
import io.terrakube.api.plugin.subscription.JobStatusPublisher;
import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import io.terrakube.api.plugin.state.model.state.StateModel;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.state.model.outputs.OutputData;
import io.terrakube.api.plugin.state.model.outputs.StateOutput;
import io.terrakube.api.plugin.state.model.outputs.StateOutputs;
import io.terrakube.api.plugin.state.model.state.StateData;
import io.terrakube.api.plugin.state.model.workspace.WorkspaceData;
import io.terrakube.api.plugin.state.model.workspace.WorkspaceList;
import io.terrakube.api.plugin.state.model.workspace.WorkspaceModel;
import io.terrakube.api.plugin.state.model.workspace.tags.TagBindingList;
import io.terrakube.api.plugin.state.model.workspace.tags.TagBindingModel;
import io.terrakube.api.plugin.state.model.workspace.tags.TagDataList;
import io.terrakube.api.plugin.state.model.workspace.tags.TagModel;
import io.terrakube.api.plugin.logs.StepLogService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.model.StepOutputStream;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.AddressRepository;
import io.terrakube.api.repository.ArchiveRepository;
import io.terrakube.api.repository.ContentRepository;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TagRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.repository.WorkspaceTagRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.tag.Tag;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.tag.WorkspaceTag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemoteTfeServiceTest {
    private JobOutcomeMetrics outcomes;

    private final JobRepository jobRepository = Mockito.mock(JobRepository.class);
    private final ContentRepository contentRepository = Mockito.mock(ContentRepository.class);
    private final OrganizationRepository organizationRepository = Mockito.mock(OrganizationRepository.class);
    private final WorkspaceRepository workspaceRepository = Mockito.mock(WorkspaceRepository.class);
    private final HistoryRepository historyRepository = Mockito.mock(HistoryRepository.class);
    private final TemplateRepository templateRepository = Mockito.mock(TemplateRepository.class);
    private final ScheduleJobService scheduleJobService = Mockito.mock(ScheduleJobService.class);
    private final StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
    private final StepRepository stepRepository = Mockito.mock(StepRepository.class);
    @SuppressWarnings("rawtypes")
    private final RedisTemplate redisTemplate = Mockito.mock(RedisTemplate.class);
    private final TagRepository tagRepository = Mockito.mock(TagRepository.class);
    private final WorkspaceTagRepository workspaceTagRepository = Mockito.mock(WorkspaceTagRepository.class);
    private final TeamTokenService teamTokenService = Mockito.mock(TeamTokenService.class);
    private final ArchiveRepository archiveRepository = Mockito.mock(ArchiveRepository.class);
    private final AccessRepository accessRepository = Mockito.mock(AccessRepository.class);
    private final EncryptionService encryptionService = Mockito.mock(EncryptionService.class);
    private final AddressRepository addressRepository = Mockito.mock(AddressRepository.class);
    private final ProjectRepository projectRepository = Mockito.mock(ProjectRepository.class);
    private final VariableRepository variableRepository = Mockito.mock(VariableRepository.class);
    private final GlobalVarRepository globalVarRepository = Mockito.mock(GlobalVarRepository.class);
    private final RbacService rbacService = Mockito.mock(RbacService.class);
    private final JobNotificationTrigger jobNotificationTrigger = Mockito.mock(JobNotificationTrigger.class);
    private final ProjectDefaultTagService projectDefaultTagService = Mockito.mock(ProjectDefaultTagService.class);

    @ParameterizedTest
    @CsvSource({"pending,running", "running,running", "queue,running", "approved,running", "waitingApproval,finished",
            "completed,finished", "noChanges,finished", "failed,errored", "cancelled,errored", "rejected,errored"})
    void cliPlanFinishesOnlyWhenItsApprovalGateCanAcceptTheApply(JobStatus status, String expected) {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(9841);
        job.setStatus(status);
        Organization org = organization("sample-org");
        Team approvers = team("approvers");
        org.setTeam(List.of(approvers));
        job.setOrganization(org);
        job.setWorkspace(workspace("sample", org));
        Step plan = new Step();
        plan.setStepNumber(100);
        plan.setStatus(JobStatus.completed);
        Step approval = new Step();
        approval.setStepNumber(150);
        approval.setStatus(JobStatus.pending);
        job.setStep(List.of(plan, approval));
        when(jobRepository.findById(9841)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(9841)).thenReturn(job);
        JwtAuthenticationToken user = approverOf(job);
        assertEquals(expected, service.getPlan(9841, user).getData().getAttributes().get("status"));
        approval.setStatus(JobStatus.completed);
        assertEquals("finished", service.getPlan(9841, user).getData().getAttributes().get("status"));
        job.setStep(List.of(plan));
        assertEquals("finished", service.getPlan(9841, user).getData().getAttributes().get("status"));
    }

    @ParameterizedTest
    @CsvSource({"completed", "pending"})
    void unchangedCliPlansFinishWithoutWaitingForApproval(JobStatus status) {
        RemoteTfeService service = remoteTfeService();
        Job job = jobWaitingAtTheApprovalStep(status);
        job.setPlanChanges(false);
        Step plan = new Step();
        plan.setStepNumber(100);
        plan.setStatus(JobStatus.completed);
        job.setStep(List.of(plan, job.getStep().getFirst()));
        JwtAuthenticationToken user = approverOf(job);

        assertEquals("finished", service.getPlan(job.getId(), user).getData().getAttributes().get("status"));
    }

    @ParameterizedTest
    @CsvSource({"rejected,rejected,notExecuted,canceled", "waitingApproval,pending,pending,pending",
            "noChanges,notExecuted,notExecuted,pending", "completed,notExecuted,notExecuted,pending"})
    void cliApplyIsCanceledOnlyWhenTheRunWasDiscarded(JobStatus status, JobStatus approvalStatus,
            JobStatus applyStatus, String expected) {
        RemoteTfeService service = remoteTfeService();
        Job job = jobWithApplyStep(status, approvalStatus, applyStatus);
        JwtAuthenticationToken user = approverOf(job);

        assertEquals(expected, service.getApply(job.getId(), user).getData().getAttributes().get("status"));
    }

    @ParameterizedTest
    @CsvSource({"rejected,rejected,notExecuted,canceled", "waitingApproval,pending,pending,pending",
            "noChanges,notExecuted,notExecuted,pending", "completed,notExecuted,notExecuted,pending"})
    void cliRunIncludesTheSameApplyStatus(JobStatus status, JobStatus approvalStatus,
            JobStatus applyStatus, String expected) {
        RemoteTfeService service = remoteTfeService();
        Job job = jobWithApplyStep(status, approvalStatus, applyStatus);
        JwtAuthenticationToken user = approverOf(job);

        ApplyRunModel apply = (ApplyRunModel) service.getRun(job.getId(), "apply", user).getIncluded().getFirst();

        assertEquals(expected, apply.getAttributes().get("status"));
    }

    private Job jobWithApplyStep(JobStatus status, JobStatus approvalStatus, JobStatus applyStatus) {
        Job job = jobWaitingAtTheApprovalStep(status);
        Step plan = new Step();
        plan.setStepNumber(100);
        plan.setStatus(JobStatus.completed);
        Step approval = job.getStep().getFirst();
        approval.setStatus(approvalStatus);
        Step apply = new Step();
        apply.setStepNumber(200);
        apply.setStatus(applyStatus);
        job.setStep(List.of(plan, approval, apply));
        return job;
    }

    @Test
    void listWorkspaceWithSearchNameUsesLoadedWorkspaceEntities() {
        RemoteTfeService service = remoteTfeService();
        JwtAuthenticationToken currentUser = currentUser();
        Organization organization = organization("sample-org");
        Workspace alpha = workspace("alpha", organization);
        Workspace alphaTools = workspace("alpha-tools", organization);
        when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(Collections.emptyList());
        when(workspaceRepository.findWorkspacesByOrganizationNameAndNameStartingWith("sample-org", "alpha"))
                .thenReturn(Optional.of(List.of(alpha, alphaTools)));
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                .thenReturn(Optional.empty());

        WorkspaceList result = service.listWorkspace("sample-org", query("search[name]", "alpha"), currentUser);

        assertEquals(2, result.getData().size());
        assertEquals("alpha", result.getData().get(0).getAttributes().get("name"));
        assertEquals("alpha-tools", result.getData().get(1).getAttributes().get("name"));
        verify(workspaceRepository, never()).getByOrganizationNameAndName(anyString(), anyString());
        verify(tagRepository, never()).getReferenceById(any());
    }

    @Test
    void listWorkspaceWithSearchTagsMatchesAllTagsWithoutPerWorkspaceTagLookups() {
        RemoteTfeService service = remoteTfeService();
        JwtAuthenticationToken currentUser = currentUser();
        Organization organization = organization("sample-org");
        Workspace prodAws = workspace("prod-aws", organization);
        Workspace prodOnly = workspace("prod-only", organization);
        Workspace devAws = workspace("dev-aws", organization);
        organization.setWorkspace(List.of(prodAws, prodOnly, devAws));

        Tag prod = tag("prod", organization);
        Tag aws = tag("aws", organization);
        Tag dev = tag("dev", organization);
        prodAws.setWorkspaceTag(List.of(workspaceTag(prod), workspaceTag(aws)));
        prodOnly.setWorkspaceTag(List.of(workspaceTag(prod)));
        devAws.setWorkspaceTag(List.of(workspaceTag(dev), workspaceTag(aws)));

        when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(Collections.emptyList());
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(organization);
        when(tagRepository.findByOrganizationName("sample-org")).thenReturn(List.of(prod, aws, dev));
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                .thenReturn(Optional.empty());

        WorkspaceList result = service.listWorkspace("sample-org", query("search[tags]", "prod,aws"), currentUser);

        assertEquals(1, result.getData().size());
        assertEquals("prod-aws", result.getData().get(0).getAttributes().get("name"));
        verify(tagRepository).findByOrganizationName("sample-org");
        verify(tagRepository, never()).getReferenceById(any());
        verify(workspaceRepository, never()).getByOrganizationNameAndName(anyString(), anyString());
    }

    @Test
    void listWorkspaceKeepsWorkspaceSpecificPermissionChecks() {
        RemoteTfeService service = remoteTfeService();
        JwtAuthenticationToken currentUser = currentUser();
        Organization organization = organization("sample-org");
        Team team = team("developers");
        organization.setTeam(List.of(team));
        Workspace workspace = workspace("restricted", organization);
        when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(List.of("developers"));
        when(workspaceRepository.findWorkspacesByOrganizationNameAndNameStartingWith("sample-org", "restricted"))
                .thenReturn(Optional.of(List.of(workspace)));
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                .thenReturn(Optional.empty());
        when(rbacService.canManageWorkspace(team)).thenReturn(false);
        when(rbacService.canManageJob(team)).thenReturn(false);
        when(rbacService.canApproveJob(team)).thenReturn(false);

        WorkspaceList result = service.listWorkspace("sample-org", query("search[name]", "restricted"), currentUser);

        Map<String, Boolean> permissions = permissions(result.getData().get(0));
        assertFalse(permissions.get("can-update"));
        assertFalse(permissions.get("can-manage-tags"));
        assertFalse(permissions.get("can-queue-run"));
        assertFalse(permissions.get("can-queue-apply"));
        assertTrue(permissions.get("can-read-settings"));
        verify(rbacService).canManageWorkspace(team);
        verify(rbacService).canManageJob(team);
        verify(rbacService).canApproveJob(team);
    }

    @Test
    void listWorkspaceExposesVersionConstraintAsLatestForTfeCompatibility() {
        RemoteTfeService service = remoteTfeService();
        JwtAuthenticationToken currentUser = currentUser();
        Organization organization = organization("sample-org");
        Workspace constrained = workspace("constrained", organization);
        constrained.setTerraformVersion(">= 1.12.5");
        when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(Collections.emptyList());
        when(workspaceRepository.findWorkspacesByOrganizationNameAndNameStartingWith("sample-org", "constrained"))
                .thenReturn(Optional.of(List.of(constrained)));
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                .thenReturn(Optional.empty());

        WorkspaceList result = service.listWorkspace("sample-org", query("search[name]", "constrained"), currentUser);

        assertEquals("latest", result.getData().get(0).getAttributes().get("terraform-version"));
    }

    @Test
    void listWorkspaceKeepsExactVersionUnchanged() {
        RemoteTfeService service = remoteTfeService();
        JwtAuthenticationToken currentUser = currentUser();
        Organization organization = organization("sample-org");
        Workspace exact = workspace("exact", organization);
        when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(Collections.emptyList());
        when(workspaceRepository.findWorkspacesByOrganizationNameAndNameStartingWith("sample-org", "exact"))
                .thenReturn(Optional.of(List.of(exact)));
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                .thenReturn(Optional.empty());

        WorkspaceList result = service.listWorkspace("sample-org", query("search[name]", "exact"), currentUser);

        assertEquals("1.6.0", result.getData().get(0).getAttributes().get("terraform-version"));
    }

    @ParameterizedTest
    @CsvSource({"100", "200"})
    void cliReadsSchedulerDispatchErrorWithoutExecutorLogs(int stepNumber) {
        RemoteTfeService service = remoteTfeService();
        String message = "Error sending to executor: Could not prepare dynamic credentials.";
        Step step = new Step();
        step.setStepNumber(stepNumber);
        step.setStatus(JobStatus.failed);
        step.setDispatchError(message);
        Job job = new Job();
        job.setId(123);
        job.setStatus(JobStatus.failed);
        job.setStep(List.of(step));
        when(encryptionService.decrypt("token")).thenReturn("123");
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));

        BiFunction<Integer, Integer, byte[]> read = stepNumber == 100
                ? (offset, limit) -> service.getPlanLogs("token", offset, limit)
                : (offset, limit) -> service.getApplyLogs("token", offset, limit);
        String expected = (stepNumber == 200 ? "\n\n\n" : "") + message + "\n";
        assertEquals(expected.substring(0, 2), new String(read.apply(0, 2), StandardCharsets.UTF_8));
        assertEquals(expected.substring(2), new String(read.apply(2, Integer.MAX_VALUE), StandardCharsets.UTF_8));
        assertEquals(0, read.apply(expected.length(), 16).length);
        Mockito.verifyNoInteractions(redisTemplate, storageTypeService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void applyLogsReportEarlierDispatchFailureOnlyWhenPhaseOutputIsMissing() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(123);
        job.setOrganization(organization("sample-org"));
        Step policy = new Step();
        policy.setStepNumber(150);
        policy.setStatus(JobStatus.failed);
        policy.setDispatchError("Error sending to executor: Could not prepare dynamic credentials.");
        Step apply = new Step();
        apply.setId(UUID.randomUUID());
        apply.setStepNumber(200);
        apply.setStatus(JobStatus.failed);
        job.setStep(List.of(apply, policy));
        when(encryptionService.decrypt("token")).thenReturn("123");
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));
        StreamOperations<String, String, String> stream = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(stream);
        when(stream.read(any(StreamOffset.class))).thenReturn(List.of());

        StepLogService archive = Mockito.mock(StepLogService.class);
        service.setStepLogService(archive);
        when(archive.resolve(job.getOrganization().getId().toString(), "123", apply.getId().toString()))
                .thenReturn(StepLogService.StepLog.missing());
        String expected = "\n\n\nStep 150: Error sending to executor: Could not prepare dynamic credentials.\n";
        assertEquals(expected, new String(service.getApplyLogs("token", 0, 500), StandardCharsets.UTF_8));
        assertEquals(expected.substring(20), new String(service.getApplyLogs("token", 20, 500), StandardCharsets.UTF_8));
        assertEquals(0, service.getApplyLogs("token", expected.length(), 500).length);

        Mockito.doThrow(new IllegalStateException("archive unavailable")).when(archive)
                .resolve(job.getOrganization().getId().toString(), "123", apply.getId().toString());
        assertEquals(expected.substring(5), new String(service.getApplyLogs("token", 5, 500), StandardCharsets.UTF_8));

        apply.setStatus(JobStatus.completed);
        assertEquals(0, service.getApplyLogs("token", 0, 500).length);
        apply.setStatus(JobStatus.failed);

        Mockito.doReturn(StepLogService.StepLog.cached("apply log".getBytes(StandardCharsets.UTF_8))).when(archive)
                .resolve(job.getOrganization().getId().toString(), "123", apply.getId().toString());
        assertEquals("apply log", new String(service.getApplyLogs("token", 0, 500), StandardCharsets.UTF_8));
        assertEquals(0, service.getApplyLogs("token", 9, 500).length);
    }

    @ParameterizedTest
    @CsvSource({"live", "cached", "ranged", "unknownLength"})
    @SuppressWarnings("unchecked")
    void planReaderReceivesPreApprovalFailureAfterConsumingPlan(String source) {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(123);
        job.setStatus(JobStatus.running);
        job.setPlanChanges(true);
        job.setOrganization(organization("sample-org"));
        Step plan = new Step();
        plan.setId(UUID.randomUUID());
        plan.setStepNumber(100);
        plan.setStatus(JobStatus.completed);
        Step custom = new Step();
        custom.setStepNumber(125);
        custom.setStatus(JobStatus.pending);
        Step approval = new Step();
        approval.setStepNumber(150);
        approval.setStatus(JobStatus.pending);
        job.setStep(List.of(plan, approval, custom));
        when(encryptionService.decrypt("token")).thenReturn("123");
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));

        String line = "plan ✓";
        byte[] body = (line + "\n").getBytes(StandardCharsets.UTF_8);
        StreamOperations<String, String, String> stream = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(stream);
        if ("live".equals(source)) {
            when(stream.read(any(StreamOffset.class))).thenReturn(List.of(MapRecord.create("123", Map.of("output", line))));
        } else {
            StepLogService archive = Mockito.mock(StepLogService.class);
            service.setStepLogService(archive);
            when(archive.resolve(anyString(), anyString(), anyString())).thenReturn(switch (source) {
                case "cached" -> StepLogService.StepLog.cached(body);
                case "ranged" -> StepLogService.StepLog.streamable(body.length);
                default -> StepLogService.StepLog.streamable(-1);
            });
            when(archive.openStream(anyString(), anyString(), anyString(), any(), eq(false))).thenAnswer(call -> {
                ByteRange range = call.getArgument(3);
                int start = range == null ? 0 : (int) range.getStart();
                int end = range == null ? body.length : (int) Math.min(body.length, range.getEnd() + 1);
                return StepOutputStream.of(new ByteArrayInputStream(body, start, end - start), end - start, body.length);
            });
        }

        assertArrayEquals(body, service.getPlanLogs("token", 0, 500));
        String message = "Error sending to executor: Could not prepare dynamic credentials.";
        custom.setDispatchError(message);
        custom.setStatus(JobStatus.failed);
        approval.setStatus(JobStatus.failed);
        job.setStatus(JobStatus.failed);
        String tail = "\nStep 125: " + message + "\n";
        assertEquals(tail, new String(service.getPlanLogs("token", body.length, 500), StandardCharsets.UTF_8));
        assertEquals("\n" + tail.substring(0, 3), new String(service.getPlanLogs("token", body.length - 1, 4), StandardCharsets.UTF_8));
        assertEquals(tail.substring(3), new String(service.getPlanLogs("token", body.length + 3, Integer.MAX_VALUE), StandardCharsets.UTF_8));
        assertEquals(0, service.getPlanLogs("token", body.length + tail.length(), 20).length);

        approval.setStatus(JobStatus.completed);
        assertArrayEquals(body, service.getPlanLogs("token", 0, 500));
    }

    // The CLI renders `tofu plan` output straight from the bytes this returns. The executor now
    // writes a diagnostic's full rendering (header + `on <file> line <n>` + snippet + detail) to
    // the job's step-100 log stream as several lines; getPlanLogs must hand all of them back, not
    // drop everything after the "Error:" header, and the offset/limit slice must not chop the
    // block when a page big enough to hold it is requested.
    @Test
    @SuppressWarnings("unchecked")
    void planLogsReturnTheFullMultiLineDiagnosticBlock() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(123);
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        planStep.setStatus(JobStatus.failed);
        planStep.setName("Error sending to executor: a user-defined template step");
        job.setStep(List.of(planStep));

        when(encryptionService.decrypt("encrypted-plan-id")).thenReturn("123");
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));

        String executorConsole = String.join("\n",
                "Plan: 0 to add, 0 to change, 0 to destroy.",
                "",
                "Error: Unsupported attribute",
                "",
                "  on main.tf line 12, in resource \"aws_instance\" \"web\":",
                "  12:   subnet = aws_subnet.main.identifier",
                "",
                "This object has no argument, nested block, or exported attribute named \"identifier\".");

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("123", Map.of("output", executorConsole))));

        String logs = new String(service.getPlanLogs("encrypted-plan-id", 0, 500_000), StandardCharsets.UTF_8);

        assertTrue(logs.contains("on main.tf line 12, in resource \"aws_instance\" \"web\":"), logs);
        assertTrue(logs.contains("12:   subnet = aws_subnet.main.identifier"), logs);
        assertTrue(logs.contains(
                "This object has no argument, nested block, or exported attribute named \"identifier\"."), logs);
    }

    // getPlanLogs/getApplyLogs must pass exactly one StreamOffset for the job id. The second
    // offset they used to pass was StreamOffset.latest(), i.e. "$", which contributes nothing to
    // a historical read and only duplicates the stream key in the XREAD. Redis and Valkey tolerate
    // the repeated key; other Redis-protocol servers reject it outright, and the resulting
    // exception left the caller with empty logs. Regression coverage: a test only asserting the
    // returned log text would still pass against the old two-offset call under a lenient mock,
    // so this pins the call shape instead.
    @Test
    @SuppressWarnings("unchecked")
    void getPlanLogsReadsWithExactlyOneStreamOffsetForTheJobId() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(456);
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        when(encryptionService.decrypt("encrypted-plan-id")).thenReturn("456");
        when(jobRepository.findById(456)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        ArgumentCaptor<StreamOffset[]> offsetsCaptor = ArgumentCaptor.forClass(StreamOffset[].class);
        when(streamOperations.read(offsetsCaptor.capture()))
                .thenReturn(List.of(MapRecord.create("456", Map.of("output", "line 1"))));

        service.getPlanLogs("encrypted-plan-id", 0, 500);

        StreamOffset[] offsets = offsetsCaptor.getValue();
        assertEquals(1, offsets.length);
        assertEquals("456", offsets[0].getKey());
    }

    // Same bug, same fix, in the sibling method: getApplyLogs must also pass exactly one
    // StreamOffset for the job id.
    @Test
    @SuppressWarnings("unchecked")
    void getApplyLogsReadsWithExactlyOneStreamOffsetForTheJobId() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(789);
        Step applyStep = new Step();
        applyStep.setId(UUID.randomUUID());
        applyStep.setStepNumber(200);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-id")).thenReturn("789");
        when(jobRepository.findById(789)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        ArgumentCaptor<StreamOffset[]> offsetsCaptor = ArgumentCaptor.forClass(StreamOffset[].class);
        when(streamOperations.read(offsetsCaptor.capture()))
                .thenReturn(List.of(MapRecord.create("789", Map.of("output", "line 1"))));

        service.getApplyLogs("encrypted-apply-id", 0, 500);

        StreamOffset[] offsets = offsetsCaptor.getValue();
        assertEquals(1, offsets.length);
        assertEquals("789", offsets[0].getKey());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getApplyLogsFiltersByStepId() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(800);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-id-2")).thenReturn("800");
        when(jobRepository.findById(800)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(
                        MapRecord.create("800", Map.of("stepId", UUID.randomUUID().toString(), "output", "plan line")),
                        MapRecord.create("800", Map.of("stepId", applyStepId.toString(), "output", "apply line 1")),
                        MapRecord.create("800", Map.of("stepId", applyStepId.toString(), "output", "Apply complete!"))
                ));

        String logs = new String(service.getApplyLogs("encrypted-apply-id-2", 0, 500), StandardCharsets.UTF_8);

        assertFalse(logs.contains("plan line"), logs);
        assertTrue(logs.contains("apply line 1"), logs);
        assertTrue(logs.contains("Apply complete!"), logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getApplyLogsFallsBackToStorageWhenRedisIsEmpty() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(801);
        Organization org = organization("sample-org");
        job.setOrganization(org);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-id-3")).thenReturn("801");
        when(jobRepository.findById(801)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class))).thenReturn(Collections.emptyList());

        when(storageTypeService.getStepOutput(org.getId().toString(), "801", applyStepId.toString()))
                .thenReturn("Apply output from storage\nApply complete!\n".getBytes(StandardCharsets.UTF_8));

        String logs = new String(service.getApplyLogs("encrypted-apply-id-3", 0, 500), StandardCharsets.UTF_8);

        assertTrue(logs.contains("Apply output from storage"), logs);
        assertTrue(logs.contains("Apply complete!"), logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getPlanLogsFallsBackToStorageWhenRedisIsEmpty() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(802);
        Organization org = organization("sample-org");
        job.setOrganization(org);
        UUID planStepId = UUID.randomUUID();
        Step planStep = new Step();
        planStep.setId(planStepId);
        planStep.setStepNumber(100);
        planStep.setStatus(JobStatus.completed);
        job.setStep(List.of(planStep));

        when(encryptionService.decrypt("encrypted-plan-id-1")).thenReturn("802");
        when(jobRepository.findById(802)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class))).thenReturn(Collections.emptyList());

        when(storageTypeService.getStepOutput(org.getId().toString(), "802", planStepId.toString()))
                .thenReturn("Plan output from storage\nPlan: 1 to add\n".getBytes(StandardCharsets.UTF_8));

        String logs = new String(service.getPlanLogs("encrypted-plan-id-1", 0, 500), StandardCharsets.UTF_8);

        assertTrue(logs.contains("Plan output from storage"), logs);
        assertTrue(logs.contains("Plan: 1 to add"), logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void planStepWithNoChangesStatusFallsBackToStorageWhenRedisIsEmpty() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(8021);
        Organization org = organization("sample-org");
        job.setOrganization(org);
        UUID planStepId = UUID.randomUUID();
        Step planStep = new Step();
        planStep.setId(planStepId);
        planStep.setStepNumber(100);
        planStep.setStatus(JobStatus.noChanges);
        job.setStep(List.of(planStep));

        when(encryptionService.decrypt("encrypted-plan-nochanges")).thenReturn("8021");
        when(jobRepository.findById(8021)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class))).thenReturn(Collections.emptyList());

        when(storageTypeService.getStepOutput(org.getId().toString(), "8021", planStepId.toString()))
                .thenReturn("No changes. Your infrastructure matches the configuration.\n".getBytes(StandardCharsets.UTF_8));

        String logs = new String(service.getPlanLogs("encrypted-plan-nochanges", 0, 500), StandardCharsets.UTF_8);

        assertTrue(logs.contains("No changes. Your infrastructure matches the configuration."), logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void runningStepWithEmptyStreamDoesNotTouchStorage() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(803);
        Organization org = organization("sample-org");
        job.setOrganization(org);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.running);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-running")).thenReturn("803");
        when(jobRepository.findById(803)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class))).thenReturn(Collections.emptyList());

        byte[] logs = service.getApplyLogs("encrypted-apply-running", 0, 500);

        assertEquals(0, logs.length);
        verify(storageTypeService, never()).getStepOutput(any(), any(), any());
        verify(storageTypeService, never()).getStepOutputStream(any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getStepLogsOffsetPastEndReturnsEmptyArray() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(804);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-804")).thenReturn("804");
        when(jobRepository.findById(804)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(
                        MapRecord.create("804", Map.of("stepId", applyStepId.toString(), "output", "short output"))
                ));

        byte[] logs = service.getApplyLogs("encrypted-apply-804", 1000, 500);

        assertEquals(0, logs.length);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getStepLogsIncludesRecordsWithoutStepIdForCompatibility() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(805);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-805")).thenReturn("805");
        when(jobRepository.findById(805)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        Map<String, String> dataWithoutStepId = new HashMap<>();
        dataWithoutStepId.put("output", "legacy line without stepId");
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(
                        MapRecord.create("805", dataWithoutStepId)
                ));

        String logs = new String(service.getApplyLogs("encrypted-apply-805", 0, 500), StandardCharsets.UTF_8);

        assertTrue(logs.contains("legacy line without stepId"), logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getStepLogsByteOffsetHandlesMultiByteUtf8WithoutDrift() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(806);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-806")).thenReturn("806");
        when(jobRepository.findById(806)).thenReturn(Optional.of(job));

        String line = "✓ done";
        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(
                        MapRecord.create("806", Map.of("stepId", applyStepId.toString(), "output", line))
                ));

        byte[] sliced = service.getApplyLogs("encrypted-apply-806", 3, 50);
        assertEquals(" done\n", new String(sliced, StandardCharsets.UTF_8));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getApplyLogsUsesStepLogServiceWhenPresent() {
        RemoteTfeService service = remoteTfeService();
        StepLogService stepLogService = Mockito.mock(StepLogService.class);
        service.setStepLogService(stepLogService);

        Job job = new Job();
        job.setId(807);
        Organization org = organization("sample-org");
        job.setOrganization(org);
        UUID applyStepId = UUID.randomUUID();
        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);
        job.setStep(List.of(applyStep));

        when(encryptionService.decrypt("encrypted-apply-807")).thenReturn("807");
        when(jobRepository.findById(807)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class))).thenReturn(Collections.emptyList());

        byte[] cachedBody = "Cached apply log from StepLogService\n".getBytes(StandardCharsets.UTF_8);
        when(stepLogService.resolve(org.getId().toString(), "807", applyStepId.toString()))
                .thenReturn(StepLogService.StepLog.cached(cachedBody));

        byte[] logs = service.getApplyLogs("encrypted-apply-807", 0, 500);

        assertEquals("Cached apply log from StepLogService\n", new String(logs, StandardCharsets.UTF_8));
    }

    @Test
    void getRunDoesNotIncludeApplyWhenIncludeContainsPartialWord() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(901);
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace workspace = workspace("sample", org);
        job.setOrganization(org);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.running);

        when(jobRepository.findById(901)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(901)).thenReturn(job);
        when(teamTokenService.getCurrentGroups(any())).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);
        JwtAuthenticationToken user = currentUser();

        RunsData runData = service.getRun(901, "workspace,applies", user);

        assertNotNull(runData);
        assertNull(runData.getIncluded(), "Included should be null or not contain ApplyRunModel when 'applies' is passed");
    }

    @Test
    void getRunIncludesApplyAndPlanInIncludedSectionWhenRequested() {
        RemoteTfeService service = remoteTfeService();

        Job job = new Job();
        job.setId(900);
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace workspace = workspace("sample", org);
        job.setOrganization(org);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.running);

        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        planStep.setStatus(JobStatus.completed);

        Step applyStep = new Step();
        applyStep.setId(UUID.randomUUID());
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.running);

        job.setStep(List.of(planStep, applyStep));

        when(jobRepository.findById(900)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(900)).thenReturn(job);
        when(encryptionService.encrypt(Mockito.startsWith("900"))).thenReturn("encrypted-900");
        when(teamTokenService.getCurrentGroups(any())).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);
        JwtAuthenticationToken user = currentUser();

        RunsData runData = service.getRun(900, "plan,apply", user);

        assertNotNull(runData);
        assertNotNull(runData.getIncluded());
        assertEquals(2, runData.getIncluded().size());
        boolean hasApply = runData.getIncluded().stream().anyMatch(res -> res instanceof ApplyRunModel);
        boolean hasPlan = runData.getIncluded().stream().anyMatch(res -> res instanceof PlanRunModel);
        assertTrue(hasApply, "Should include apply model");
        assertTrue(hasPlan, "Should include plan model");
    }

    @ParameterizedTest
    @CsvSource({"false, auditor@example.com", "true, auditor@example.com", "false,", "true,"})
    void cliApprovalRecordsActorAndDoesNotOverwriteOnRetry(boolean planOnly, String auditor) {
        RemoteTfeService service = spy(remoteTfeService());
        var jobWriter = Mockito.mock(io.terrakube.api.plugin.execution.JobCreationWriter.class);
        Mockito.lenient().when(jobWriter.activate(any(Job.class))).thenAnswer(call -> call.getArgument(0));
        ReflectionTestUtils.setField(service, "jobCreationWriter", jobWriter);
        ReflectionTestUtils.setField(service, "jobApprovalService",
                new JobApprovalService(() -> Optional.ofNullable(auditor)));
        JwtAuthenticationToken user = new JwtAuthenticationToken(Jwt.withTokenValue("token")
                .header("alg", "none").issuer("issuer").subject("cli-user-id").build());
        Organization org = organization("sample-org");
        Team approvers = team("approvers");
        org.setTeam(List.of(approvers));
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("approvers"));
        when(rbacService.canApproveJob(approvers)).thenReturn(true);
        when(rbacService.canManageWorkspace(approvers)).thenReturn(true);
        Job job = new Job();
        job.setId(3554);
        job.setOrganization(org);
        job.setWorkspace(workspace("sample", org));
        job.setStatus(planOnly ? JobStatus.completed
                : JobStatus.waitingApproval);
        Step step = new Step();
        step.setId(UUID.randomUUID());
        step.setStepNumber(planOnly ? 100 : 150);
        step.setStatus(JobStatus.pending);
        job.setStep(new ArrayList<>(List.of(step)));
        when(jobRepository.findById(3554)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(3554)).thenReturn(job);
        when(jobRepository.save(job)).thenReturn(job);
        when(stepRepository.save(any(Step.class))).thenAnswer(call -> call.getArgument(0));
        when(templateRepository.getByOrganizationNameAndName("sample-org", "Terraform-Plan/Apply-Cli"))
                .thenReturn(new Template());
        doReturn(null).when(service).getRun(3554, null, user);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.runApply(3554, user);
            if (planOnly) {
                verify(jobWriter).activate(job);
            }
            assertEquals(auditor == null ? "cli-user-id" : auditor, job.getApprovedBy());
            assertNotNull(job.getApprovedAt());
            var approvedAt = job.getApprovedAt();
            if (planOnly) {
                // A fresh request also loads the approval step created by the first request.
                Step approvalStep = new Step();
                approvalStep.setStepNumber(150);
                approvalStep.setStatus(JobStatus.pending);
                job.getStep().add(approvalStep);
            }
            service.runApply(3554, user);
            assertEquals(approvedAt, job.getApprovedAt());
            var callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, callbacks.size());
            callbacks.forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void cliApprovalIsRefusedWhilePolicyBlocksTheJob(boolean planOnly) {
        RemoteTfeService service = spy(remoteTfeService());
        PolicyApprovalGuard guard = Mockito.mock(PolicyApprovalGuard.class);
        service.setPolicyApprovalGuard(guard);
        JwtAuthenticationToken user = new JwtAuthenticationToken(Jwt.withTokenValue("token")
                .header("alg", "none").issuer("issuer").subject("cli-user-id").build());
        Organization org = organization("sample-org");
        Team approvers = team("approvers");
        org.setTeam(List.of(approvers));
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("approvers"));
        when(rbacService.canApproveJob(approvers)).thenReturn(true);
        when(rbacService.canManageWorkspace(approvers)).thenReturn(true);
        Job job = new Job();
        job.setId(3554);
        job.setOrganization(org);
        job.setWorkspace(workspace("sample", org));
        job.setStatus(planOnly ? JobStatus.completed : JobStatus.waitingApproval);
        Step step = new Step();
        step.setId(UUID.randomUUID());
        step.setStepNumber(planOnly ? 100 : 150);
        step.setStatus(JobStatus.pending);
        job.setStep(new ArrayList<>(List.of(step)));
        when(jobRepository.findById(3554)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(3554)).thenReturn(job);
        when(guard.blockingReason(job)).thenReturn(Optional.of("Job 3554 cannot be approved: policy"));

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class, () -> service.runApply(3554, user));

        assertEquals(HttpStatus.CONFLICT, thrown.getStatusCode());
        assertNull(job.getApprovedAt());
        verify(stepRepository, never()).save(any(Step.class));
        verify(jobRepository, never()).save(any(Job.class));
    }

    @ParameterizedTest
    @CsvSource({"pending", "queue", "running"})
    void cliApprovalIsRefusedWhileTheRunIsStillPlanning(JobStatus status) {
        RemoteTfeService service = spy(remoteTfeService());
        PolicyApprovalGuard guard = Mockito.mock(PolicyApprovalGuard.class);
        service.setPolicyApprovalGuard(guard);
        Job job = jobWaitingAtTheApprovalStep(status);
        JwtAuthenticationToken user = approverOf(job);

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class, () -> service.runApply(3554, user));

        // No policy result exists yet while the plan runs, so the guard could not block anything.
        assertEquals(HttpStatus.CONFLICT, thrown.getStatusCode());
        assertNull(job.getApprovedAt());
        verify(guard, never()).blockingReason(any());
        verify(stepRepository, never()).save(any(Step.class));
        verify(jobRepository, never()).save(any(Job.class));
    }

    @Test
    void cliApprovalFailsClosedWhenThereIsNoPolicyGuard() {
        RemoteTfeService service = spy(remoteTfeServiceWithoutPolicyGuard());
        Job job = jobWaitingAtTheApprovalStep(JobStatus.waitingApproval);
        JwtAuthenticationToken user = approverOf(job);

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class, () -> service.runApply(3554, user));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, thrown.getStatusCode());
        assertNull(job.getApprovedAt());
        verify(jobRepository, never()).save(any(Job.class));
    }

    private Job jobWaitingAtTheApprovalStep(JobStatus status) {
        Organization org = organization("sample-org");
        Team approvers = team("approvers");
        org.setTeam(List.of(approvers));
        Job job = new Job();
        job.setId(3554);
        job.setOrganization(org);
        job.setWorkspace(workspace("sample", org));
        job.setStatus(status);
        Step step = new Step();
        step.setId(UUID.randomUUID());
        step.setStepNumber(150);
        step.setStatus(JobStatus.pending);
        job.setStep(new ArrayList<>(List.of(step)));
        when(jobRepository.findById(3554)).thenReturn(Optional.of(job));
        when(jobRepository.getReferenceById(3554)).thenReturn(job);
        return job;
    }

    private JwtAuthenticationToken approverOf(Job job) {
        JwtAuthenticationToken user = new JwtAuthenticationToken(Jwt.withTokenValue("token")
                .header("alg", "none").issuer("issuer").subject("cli-user-id").build());
        Team approvers = job.getOrganization().getTeam().get(0);
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("approvers"));
        when(rbacService.canApproveJob(approvers)).thenReturn(true);
        when(rbacService.canManageWorkspace(approvers)).thenReturn(true);
        return user;
    }

    // --- key/value tags (tag bindings) ---

    @Test
    void listWorkspaceWithTaggedFilterMatchesKeyAndValue() {
        TagFixture fixture = new TagFixture();
        Workspace prod = fixture.workspace("app-prod", "env", "prod");
        fixture.workspace("app-dev", "env", "dev");
        fixture.workspace("app-untagged");

        // The CLI repeats the keys of key/value tags in search[tags]
        WorkspaceList result = fixture.service.listWorkspace("sample-org", query(
                "filter[tagged][0][key]", "env", "filter[tagged][0][value]", "prod", "search[tags]", "env"),
                fixture.currentUser);

        assertEquals(List.of(prod.getName()), names(result));
    }

    @Test
    void listWorkspaceWithTaggedFilterWithoutValueMatchesAnyValueOfTheKey() {
        TagFixture fixture = new TagFixture();
        fixture.workspace("app-prod", "env", "prod");
        fixture.workspace("app-keyonly", "env", null);
        fixture.workspace("app-other", "team", "infra");

        WorkspaceList result = fixture.service.listWorkspace("sample-org", query(
                "filter[tagged][0][key]", "env", "filter[tagged][0][value]", ""), fixture.currentUser);

        assertEquals(List.of("app-keyonly", "app-prod"), names(result));
    }

    @Test
    void listWorkspaceWithTaggedFilterRequiresEveryPairWhateverTheIndexes() {
        TagFixture fixture = new TagFixture();
        Workspace match = fixture.workspace("match", "env", "prod", "team", "infra");
        fixture.workspace("wrong-team", "env", "prod", "team", "apps");
        fixture.workspace("env-only", "env", "prod");

        // Go map iteration order: indexes arrive unordered and not necessarily contiguous
        WorkspaceList result = fixture.service.listWorkspace("sample-org", query(
                "filter[tagged][3][value]", "infra", "filter[tagged][0][key]", "env",
                "filter[tagged][3][key]", "team", "filter[tagged][0][value]", "prod"), fixture.currentUser);

        assertEquals(List.of(match.getName()), names(result));
    }

    @Test
    void listWorkspaceAppliesAllFiltersTogetherWithoutDuplicates() {
        TagFixture fixture = new TagFixture();
        Project project = new Project();
        project.setId(UUID.randomUUID());
        Workspace match = fixture.workspace("app-prod", "env", "prod", "app", null);
        match.setProject(project);
        Workspace otherProject = fixture.workspace("app-prod-2", "env", "prod", "app", null);
        Workspace otherName = fixture.workspace("web-prod", "env", "prod", "app", null);
        otherName.setProject(project);
        when(workspaceRepository.findWorkspacesByOrganizationNameAndNameStartingWith("sample-org", "app"))
                .thenReturn(Optional.of(List.of(match, otherProject)));

        WorkspaceList result = fixture.service.listWorkspace("sample-org", query(
                "search[name]", "app", "search[tags]", "app,env", "filter[tagged][0][key]", "env",
                "filter[tagged][0][value]", "prod", "filter[project][id]", project.getId().toString()),
                fixture.currentUser);

        assertEquals(List.of(match.getName()), names(result));
    }

    @Test
    void listWorkspaceWithoutAnyFilterReturnsNothing() {
        TagFixture fixture = new TagFixture();
        fixture.workspace("app-prod", "env", "prod");

        WorkspaceList result = fixture.service.listWorkspace("sample-org", query(), fixture.currentUser);

        assertTrue(result.getData().isEmpty());
        assertEquals(0, pagination(result).get("total-count"));
    }

    @Test
    void listWorkspacePagesMatchesWithPageSize() {
        TagFixture fixture = new TagFixture();
        fixture.workspace("app-a", "env", "prod");
        fixture.workspace("app-b", "env", "prod");
        fixture.workspace("app-c", "env", "prod");

        WorkspaceList firstPage = fixture.service.listWorkspace("sample-org",
                query("search[tags]", "env", "page[size]", "2"), fixture.currentUser);
        WorkspaceList secondPage = fixture.service.listWorkspace("sample-org",
                query("search[tags]", "env", "page[size]", "2", "page[number]", "2"), fixture.currentUser);
        WorkspaceList pastTheEnd = fixture.service.listWorkspace("sample-org",
                query("search[tags]", "env", "page[size]", "2", "page[number]", "3"), fixture.currentUser);

        assertEquals(List.of("app-a", "app-b"), names(firstPage));
        assertEquals(paginationOf(1, 2, null, 2, 2, 3), pagination(firstPage));
        assertEquals(List.of("app-c"), names(secondPage));
        assertEquals(paginationOf(2, 2, 1, null, 2, 3), pagination(secondPage));
        assertTrue(pastTheEnd.getData().isEmpty());
        assertEquals(paginationOf(3, 2, 2, null, 2, 3), pagination(pastTheEnd));
    }

    @Test
    void listWorkspaceUsesTwentyWorkspacesPerPageByDefault() {
        TagFixture fixture = new TagFixture();
        for (int i = 1; i <= 21; i++) {
            fixture.workspace(String.format("app-%02d", i), "env", "prod");
        }

        WorkspaceList firstPage = fixture.service.listWorkspace("sample-org", query("search[tags]", "env"),
                fixture.currentUser);

        assertEquals(20, firstPage.getData().size());
        assertEquals(paginationOf(1, 20, null, 2, 2, 21), pagination(firstPage));
    }

    @Test
    @SuppressWarnings("unchecked")
    void workspaceTagNamesIncludeKeysWithAndWithoutValue() {
        TagFixture fixture = new TagFixture();
        fixture.workspace("app", "env", "prod", "legacy", null);

        WorkspaceList result = fixture.service.listWorkspace("sample-org", query("search[tags]", "legacy"),
                fixture.currentUser);

        assertEquals(List.of("env", "legacy"), result.getData().get(0).getAttributes().get("tag-names"));
    }

    @Test
    void listTagBindingsExposesKeyOnlyTagsWithEmptyValue() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "prod", "legacy", null);

        TagBindingList bindings = fixture.service.listTagBindings(workspace.getId().toString(), fixture.currentUser);

        assertEquals(List.of(Map.of("key", "env", "value", "prod"), Map.of("key", "legacy", "value", "")),
                bindings.getData().stream().map(TagBindingModel::getAttributes).toList());
        assertEquals("tag-bindings", bindings.getData().get(0).getType());
    }

    @Test
    void listTagBindingsOfUnknownWorkspaceReturnsNull() {
        TagFixture fixture = new TagFixture();

        assertNull(fixture.service.listTagBindings(UUID.randomUUID().toString(), fixture.currentUser));
    }

    @Test
    void listTagBindingsWithoutOrganizationAccessIsForbidden() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "prod");
        when(teamTokenService.getCurrentGroups(fixture.currentUser)).thenReturn(List.of("outsiders"));

        assertThrows(AccessDeniedException.class,
                () -> fixture.service.listTagBindings(workspace.getId().toString(), fixture.currentUser));
    }

    @Test
    void updateTagBindingsUpsertsByKeyAndKeepsOtherTags() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "dev", "owner", "alice");
        fixture.tag("region");

        TagBindingList result = fixture.service.updateTagBindings(workspace.getId().toString(),
                bindings("env", "prod", "region", "eu", "team", null), fixture.currentUser);

        assertEquals(List.of(Map.of("key", "env", "value", "prod"), Map.of("key", "owner", "value", "alice"),
                        Map.of("key", "region", "value", "eu"), Map.of("key", "team", "value", "")),
                result.getData().stream().map(TagBindingModel::getAttributes).toList());
        assertEquals(4, workspace.getWorkspaceTag().size());
        verify(workspaceTagRepository, never()).delete(any());
        verify(workspaceTagRepository, never()).deleteByWorkspace(any());
        // "team" is a new organization key
        verify(tagRepository).save(Mockito.argThat(tag -> "team".equals(tag.getName())));
    }

    @Test
    void updateTagBindingsWithoutManagePermissionIsForbidden() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "dev");
        when(rbacService.canManageWorkspace(fixture.team)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> fixture.service.updateTagBindings(
                workspace.getId().toString(), bindings("env", "prod"), fixture.currentUser));
        verify(workspaceTagRepository, never()).save(any());
    }

    @Test
    void updateTagBindingsRejectsKeysAndValuesTooLongForTheDatabase() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app");

        assertThrows(IllegalArgumentException.class, () -> fixture.service.updateTagBindings(
                workspace.getId().toString(), bindings("k".repeat(129), "v"), fixture.currentUser));
        assertThrows(IllegalArgumentException.class, () -> fixture.service.updateTagBindings(
                workspace.getId().toString(), bindings("env", "v".repeat(257)), fixture.currentUser));
        assertThrows(IllegalArgumentException.class, () -> fixture.service.updateTagBindings(
                workspace.getId().toString(), bindings("", "v"), fixture.currentUser));
        verify(workspaceTagRepository, never()).save(any());
    }

    @Test
    void updateTagBindingsAcceptsTheHcpTerraformMaximumLengths() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app");

        TagBindingList result = fixture.service.updateTagBindings(workspace.getId().toString(),
                bindings("k".repeat(128), "v".repeat(256)), fixture.currentUser);

        assertEquals(List.of(Map.of("key", "k".repeat(128), "value", "v".repeat(256))),
                result.getData().stream().map(TagBindingModel::getAttributes).toList());
    }

    @Test
    void updateTagBindingsRejectsMoreThanTenTagsCountingExistingKeysOnce() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", keyValues(9));

        // 9 existing keys: updating one of them and adding one new key reaches exactly 10
        TagBindingList result = fixture.service.updateTagBindings(workspace.getId().toString(),
                bindings("key-1", "changed", "key-10", "v"), fixture.currentUser);
        assertEquals(10, result.getData().size());

        // An 11th key is rejected before anything is written
        Mockito.clearInvocations(workspaceTagRepository);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> fixture.service.updateTagBindings(workspace.getId().toString(),
                        bindings("key-1", "again", "key-11", "v"), fixture.currentUser));
        assertTrue(error.getMessage().contains("at most 10 tags"));
        verify(workspaceTagRepository, never()).save(any());
    }

    @Test
    void updateTagBindingsLetsAWorkspaceAlreadyAboveTheLimitUpdateItsKeys() {
        TagFixture fixture = new TagFixture();
        // More than 10 tags can already exist, added from the UI before the limit
        Workspace workspace = fixture.workspace("app", keyValues(12));

        TagBindingList result = fixture.service.updateTagBindings(workspace.getId().toString(),
                bindings("key-1", "changed"), fixture.currentUser);
        assertEquals(12, result.getData().size());

        assertThrows(IllegalArgumentException.class, () -> fixture.service.updateTagBindings(
                workspace.getId().toString(), bindings("key-13", "v"), fixture.currentUser));
    }

    @Test
    void legacyTagsApiDoesNotOverwriteTheValueOfAKeyValueTag() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "prod");
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        TagDataList tags = new TagDataList();
        tags.setData(List.of(tagModel("env"), tagModel("app")));

        fixture.service.updateWorkspaceTags(workspace.getId().toString(), tags, fixture.currentUser);

        TagBindingList bindings = fixture.service.listTagBindings(workspace.getId().toString(), fixture.currentUser);
        assertEquals(List.of(Map.of("key", "app", "value", ""), Map.of("key", "env", "value", "prod")),
                bindings.getData().stream().map(TagBindingModel::getAttributes).toList());
    }

    // go-tfe marshals a tag name with omitempty, so a client attaching an existing tag sends its id alone.
    // Such a request was accepted before key/value tags and must keep working.
    @Test
    void legacyTagsApiIgnoresTagsSentWithoutAName() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app", "env", "prod");
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        TagModel withoutName = new TagModel();
        withoutName.setType("tags");
        withoutName.setId(UUID.randomUUID().toString());
        TagDataList tags = new TagDataList();
        tags.setData(List.of(withoutName, tagModel("app")));

        assertTrue(fixture.service.updateWorkspaceTags(workspace.getId().toString(), tags, fixture.currentUser));

        TagBindingList bindings = fixture.service.listTagBindings(workspace.getId().toString(), fixture.currentUser);
        assertEquals(List.of(Map.of("key", "app", "value", ""), Map.of("key", "env", "value", "prod")),
                bindings.getData().stream().map(TagBindingModel::getAttributes).toList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createWorkspaceAppliesTagsAndTagBindings() {
        TagFixture fixture = new TagFixture();
        AtomicReference<Workspace> saved = new AtomicReference<>();
        when(workspaceRepository.save(any(Workspace.class))).thenAnswer(invocation -> {
            Workspace created = invocation.getArgument(0);
            created.setId(UUID.randomUUID());
            created.setAccess(Collections.emptyList());
            saved.set(created);
            return created;
        });
        when(workspaceRepository.getByOrganizationNameAndName("sample-org", "created"))
                .thenAnswer(invocation -> saved.get());
        when(workspaceRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        io.terrakube.api.plugin.state.model.workspace.Relationships relationships =
                new io.terrakube.api.plugin.state.model.workspace.Relationships();
        TagDataList tags = new TagDataList();
        tags.setData(List.of(tagModel("legacy")));
        relationships.setTags(tags);
        relationships.setTagBindings(bindings("env", "prod"));
        WorkspaceModel model = new WorkspaceModel();
        model.setAttributes(new HashMap<>(Map.of("name", "created", "terraform-version", "1.9.0")));
        model.setRelationships(relationships);
        WorkspaceData request = new WorkspaceData();
        request.setData(model);

        WorkspaceData response = fixture.service.createWorkspace("sample-org", request, fixture.currentUser);

        assertEquals(List.of("env", "legacy"), response.getData().getAttributes().get("tag-names"));
        TagBindingList bindings = fixture.service.listTagBindings(response.getData().getId(), fixture.currentUser);
        assertEquals(List.of(Map.of("key", "env", "value", "prod"), Map.of("key", "legacy", "value", "")),
                bindings.getData().stream().map(TagBindingModel::getAttributes).toList());
        assertEquals(ExecutionMode.remote, saved.get().getExecutionMode());
        // A single workspace resolves only its own tags, not every tag of the organization
        verify(tagRepository, never()).findByOrganizationName(anyString());
    }

    @Test
    void createWorkspaceRejectsNameThatDiffersOnlyByCase() {
        TagFixture fixture = new TagFixture();
        when(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(fixture.organization.getId(), "payments"))
                .thenReturn(true);
        WorkspaceModel model = new WorkspaceModel();
        model.setAttributes(new HashMap<>(Map.of("name", "payments", "terraform-version", "1.9.0")));
        WorkspaceData request = new WorkspaceData();
        request.setData(model);

        io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException error = assertThrows(
                io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException.class,
                () -> fixture.service.createWorkspace("sample-org", request, fixture.currentUser));

        assertEquals(409, error.getStatus());
        verify(workspaceRepository, never()).save(any(Workspace.class));
    }

    @Test
    void createWorkspaceSetsExecutionMode() {
        TagFixture fixture = new TagFixture();
        AtomicReference<Workspace> saved = new AtomicReference<>();
        when(workspaceRepository.save(any(Workspace.class))).thenAnswer(invocation -> {
            Workspace created = invocation.getArgument(0);
            created.setId(UUID.randomUUID());
            created.setAccess(Collections.emptyList());
            saved.set(created);
            return created;
        });
        when(workspaceRepository.getByOrganizationNameAndName("sample-org", "local-ws"))
                .thenAnswer(invocation -> saved.get());
        when(workspaceRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));

        WorkspaceModel model = new WorkspaceModel();
        model.setAttributes(new HashMap<>(Map.of("name", "local-ws", "execution-mode", "local")));
        WorkspaceData request = new WorkspaceData();
        request.setData(model);

        fixture.service.createWorkspace("sample-org", request, fixture.currentUser);
        assertEquals(ExecutionMode.local, saved.get().getExecutionMode());
    }

    @Test
    void createWorkspaceFallsBackToOrganizationExecutionModeWhenOmittedOrUnknown() {
        TagFixture fixture = new TagFixture();
        fixture.organization.setExecutionMode(ExecutionMode.local);
        Map<String, Workspace> workspaces = new HashMap<>();
        when(workspaceRepository.save(any(Workspace.class))).thenAnswer(invocation -> {
            Workspace created = invocation.getArgument(0);
            created.setId(UUID.randomUUID());
            created.setAccess(Collections.emptyList());
            workspaces.put(created.getName(), created);
            return created;
        });
        when(workspaceRepository.getByOrganizationNameAndName(Mockito.eq("sample-org"), anyString()))
                .thenAnswer(invocation -> workspaces.get(invocation.getArgument(1, String.class)));
        when(workspaceRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> workspaces.values().stream()
                        .filter(ws -> ws.getId().equals(invocation.getArgument(0)))
                        .findFirst());

        // 1. Missing execution-mode attribute falls back to organization default
        WorkspaceModel missingAttrModel = new WorkspaceModel();
        missingAttrModel.setAttributes(new HashMap<>(Map.of("name", "omitted-mode-ws")));
        WorkspaceData missingRequest = new WorkspaceData();
        missingRequest.setData(missingAttrModel);

        fixture.service.createWorkspace("sample-org", missingRequest, fixture.currentUser);
        assertEquals(ExecutionMode.local, workspaces.get("omitted-mode-ws").getExecutionMode());

        // 2. Unknown execution-mode attribute (e.g. TFE "agent") logs warning and falls back to organization default
        WorkspaceModel unknownAttrModel = new WorkspaceModel();
        unknownAttrModel.setAttributes(new HashMap<>(Map.of("name", "unknown-mode-ws", "execution-mode", "agent")));
        WorkspaceData unknownRequest = new WorkspaceData();
        unknownRequest.setData(unknownAttrModel);

        fixture.service.createWorkspace("sample-org", unknownRequest, fixture.currentUser);
        assertEquals(ExecutionMode.local, workspaces.get("unknown-mode-ws").getExecutionMode());

        // 3. Explicit execution-mode ("remote") wins over organization default ("local")
        WorkspaceModel explicitAttrModel = new WorkspaceModel();
        explicitAttrModel.setAttributes(new HashMap<>(Map.of("name", "explicit-mode-ws", "execution-mode", "remote")));
        WorkspaceData explicitRequest = new WorkspaceData();
        explicitRequest.setData(explicitAttrModel);

        fixture.service.createWorkspace("sample-org", explicitRequest, fixture.currentUser);
        assertEquals(ExecutionMode.remote, workspaces.get("explicit-mode-ws").getExecutionMode());
    }

    @Test
    void createWorkspaceRejectsMoreThanTenTagsAcrossTagsAndTagBindings() {
        TagFixture fixture = new TagFixture();
        io.terrakube.api.plugin.state.model.workspace.Relationships relationships =
                new io.terrakube.api.plugin.state.model.workspace.Relationships();
        TagDataList tags = new TagDataList();
        tags.setData(List.of(tagModel("t1"), tagModel("t2"), tagModel("t3"), tagModel("t4"), tagModel("t5"),
                tagModel("shared")));
        relationships.setTags(tags);
        // "shared" is sent in both lists and counts once: 6 + 5 = 11 distinct keys
        relationships.setTagBindings(bindings("shared", "x", "b1", "1", "b2", "2", "b3", "3", "b4", "4", "b5", "5"));
        WorkspaceModel model = new WorkspaceModel();
        model.setAttributes(new HashMap<>(Map.of("name", "too-many", "terraform-version", "1.9.0")));
        model.setRelationships(relationships);
        WorkspaceData request = new WorkspaceData();
        request.setData(model);

        assertThrows(IllegalArgumentException.class,
                () -> fixture.service.createWorkspace("sample-org", request, fixture.currentUser));
        verify(workspaceRepository, never()).save(any(Workspace.class));
    }

    @Test
    void updateTagBindingsWithAKeyRepeatedInTheRequestKeepsOneBinding() {
        TagFixture fixture = new TagFixture();
        Workspace workspace = fixture.workspace("app");

        TagBindingList result = fixture.service.updateTagBindings(workspace.getId().toString(),
                bindings("env", "prod", "env", "dev"), fixture.currentUser);

        assertEquals(List.of(Map.of("key", "env", "value", "dev")),
                result.getData().stream().map(TagBindingModel::getAttributes).toList());
        assertEquals(1, workspace.getWorkspaceTag().size());
    }

    @Test
    void getCurrentWorkspaceStatePropagatesAGenuineStorageFailureInsteadOfReportingNoState() {
        RemoteTfeService service = remoteTfeService();
        Organization organization = organization("sample-org");
        Team adminTeam = team("admins");
        organization.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("app", organization);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        when(storageTypeService.getCurrentTerraformState(organization.getId().toString(), workspace.getId().toString()))
                .thenThrow(new io.terrakube.api.plugin.storage.StorageUnavailableException("S3 read failed", new RuntimeException("cause")));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> service.getCurrentWorkspaceState(workspace.getId().toString(), user));
    }

    @Test
    void getCurrentOutputsPropagatesAGenuineStorageFailureInsteadOfReportingNoOutputs() {
        RemoteTfeService service = remoteTfeService();
        Organization organization = organization("sample-org");
        Team adminTeam = team("admins");
        organization.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("app", organization);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(java.util.Optional.of(workspace));
        when(storageTypeService.getCurrentTerraformState(organization.getId().toString(), workspace.getId().toString()))
                .thenThrow(new io.terrakube.api.plugin.storage.StorageUnavailableException("S3 read failed", new RuntimeException("cause")));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> service.getCurrentOutputs(workspace.getId().toString(), user));
    }

    /**
     * An organization whose single team manages workspaces; tags and workspace tags are kept in memory
     * behind the repository mocks.
     */
    private class TagFixture {
        final RemoteTfeService service = remoteTfeService();
        final JwtAuthenticationToken currentUser = currentUser();
        final Organization organization = organization("sample-org");
        final Team team = team("admins");
        final List<Tag> tags = new ArrayList<>();
        final List<Workspace> workspaces = new ArrayList<>();

        @SuppressWarnings("unchecked")
        TagFixture() {
            organization.setTeam(List.of(team));
            organization.setWorkspace(workspaces);
            when(teamTokenService.getCurrentGroups(currentUser)).thenReturn(List.of("admins"));
            when(rbacService.canManageWorkspace(team)).thenReturn(true);
            when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(organization);
            when(tagRepository.findByOrganizationName("sample-org")).thenReturn(tags);
            when(tagRepository.getByOrganizationNameAndName(Mockito.eq("sample-org"), anyString()))
                    .thenAnswer(invocation -> findTag(invocation.getArgument(1)));
            when(tagRepository.save(any(Tag.class))).thenAnswer(invocation -> {
                Tag tag = invocation.getArgument(0);
                tag.setId(UUID.randomUUID());
                tags.add(tag);
                return tag;
            });
            when(tagRepository.findAllById(any())).thenAnswer(invocation -> {
                List<UUID> ids = new ArrayList<>();
                ((Iterable<UUID>) invocation.getArgument(0)).forEach(ids::add);
                return tags.stream().filter(tag -> ids.contains(tag.getId())).toList();
            });
            // workspace.getWorkspaceTag() plays the workspacetag table
            when(workspaceTagRepository.findByWorkspace(any(Workspace.class))).thenAnswer(invocation -> {
                Workspace workspace = invocation.getArgument(0);
                return workspace.getWorkspaceTag() == null ? List.of() : new ArrayList<>(workspace.getWorkspaceTag());
            });
            when(workspaceTagRepository.save(any(WorkspaceTag.class))).thenAnswer(invocation -> {
                WorkspaceTag workspaceTag = invocation.getArgument(0);
                if (workspaceTag.getId() == null) {
                    workspaceTag.setId(UUID.randomUUID());
                    Workspace workspace = workspaceTag.getWorkspace();
                    if (workspace.getWorkspaceTag() == null) {
                        workspace.setWorkspaceTag(new ArrayList<>());
                    }
                    workspace.getWorkspaceTag().add(workspaceTag);
                }
                return workspaceTag;
            });
            when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList()))
                    .thenReturn(Optional.empty());
        }

        Tag tag(String name) {
            Tag existing = findTag(name);
            if (existing != null) {
                return existing;
            }
            Tag tag = RemoteTfeServiceTest.this.tag(name, organization);
            tags.add(tag);
            return tag;
        }

        private Tag findTag(String name) {
            return tags.stream().filter(tag -> tag.getName().equals(name)).findFirst().orElse(null);
        }

        /** keyValues: key, value (null for a key-only tag), key, value, ... */
        Workspace workspace(String name, String... keyValues) {
            Workspace workspace = RemoteTfeServiceTest.this.workspace(name, organization);
            List<WorkspaceTag> workspaceTags = new ArrayList<>();
            for (int i = 0; i < keyValues.length; i += 2) {
                WorkspaceTag workspaceTag = workspaceTag(tag(keyValues[i]));
                workspaceTag.setValue(keyValues[i + 1]);
                workspaceTag.setWorkspace(workspace);
                workspaceTags.add(workspaceTag);
            }
            workspace.setWorkspaceTag(workspaceTags);
            workspaces.add(workspace);
            when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
            return workspace;
        }
    }

    private static MultiValueMap<String, String> parameters(String... keyValues) {
        MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            parameters.add(keyValues[i], keyValues[i + 1]);
        }
        return parameters;
    }

    private static WorkspaceListQuery query(String... keyValues) {
        return WorkspaceListQuery.from(parameters(keyValues));
    }

    /** keyValues: key, value (null to omit the value like go-tfe does for key-only tags), ... */
    private static TagBindingList bindings(String... keyValues) {
        List<TagBindingModel> data = new ArrayList<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            TagBindingModel binding = new TagBindingModel();
            binding.setType("tag-bindings");
            Map<String, Object> attributes = new HashMap<>();
            attributes.put("key", keyValues[i]);
            if (keyValues[i + 1] != null) {
                attributes.put("value", keyValues[i + 1]);
            }
            binding.setAttributes(attributes);
            data.add(binding);
        }
        TagBindingList tagBindingList = new TagBindingList();
        tagBindingList.setData(data);
        return tagBindingList;
    }

    private static TagModel tagModel(String name) {
        TagModel tagModel = new TagModel();
        tagModel.setType("tags");
        tagModel.setAttributes(Map.of("name", name));
        return tagModel;
    }

    /** key-1=v1 ... key-N=vN, in the key, value, key, value form of TagFixture.workspace */
    private static String[] keyValues(int count) {
        String[] keyValues = new String[count * 2];
        for (int i = 0; i < count; i++) {
            keyValues[i * 2] = "key-" + (i + 1);
            keyValues[i * 2 + 1] = "v" + (i + 1);
        }
        return keyValues;
    }

    private static Map<String, Object> paginationOf(int currentPage, int pageSize, Integer prevPage, Integer nextPage,
                                                    int totalPages, int totalCount) {
        Map<String, Object> pagination = new HashMap<>();
        pagination.put("current-page", currentPage);
        pagination.put("page-size", pageSize);
        pagination.put("prev-page", prevPage);
        pagination.put("next-page", nextPage);
        pagination.put("total-pages", totalPages);
        pagination.put("total-count", totalCount);
        return pagination;
    }

    private static List<String> names(WorkspaceList workspaceList) {
        return workspaceList.getData().stream().map(model -> model.getAttributes().get("name").toString()).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> pagination(WorkspaceList workspaceList) {
        return (Map<String, Object>) workspaceList.getMeta().get("pagination");
    }

    @Test
    void getCurrentWorkspaceStateReadsTerraformVersionFromPlainState() throws Exception {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team adminTeam = team("admins");
        org.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("plain", org);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        when(storageTypeService.getCurrentTerraformState(workspace.getOrganization().getId().toString(),
                workspace.getId().toString()))
                .thenReturn("{\"version\":4,\"terraform_version\":\"1.12.5\",\"serial\":7,\"lineage\":\"abc\"}"
                        .getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateData result = service.getCurrentWorkspaceState(workspace.getId().toString(), user);

        assertEquals(7, result.getData().getAttributes().get("serial"));
        assertEquals("1.12.5", result.getData().getAttributes().get("terraform-version"));
    }

    @Test
    void getCurrentWorkspaceStateHandlesOpenTofuEncryptedState() throws Exception {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team adminTeam = team("admins");
        org.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("encrypted", org);
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        when(storageTypeService.getCurrentTerraformState(workspace.getOrganization().getId().toString(),
                workspace.getId().toString()))
                .thenReturn(("{\"serial\":22,\"lineage\":\"abc\",\"meta\":{\"key_provider.pbkdf2.state\":\"e30=\"},"
                        + "\"encrypted_data\":\"Y2lwaGVydGV4dA==\",\"encryption_version\":\"v0\"}")
                        .getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateData result = service.getCurrentWorkspaceState(workspace.getId().toString(), user);

        assertEquals(22, result.getData().getAttributes().get("serial"));
        assertEquals("1.6.0", result.getData().getAttributes().get("terraform-version"));
        assertEquals("finalized", result.getData().getAttributes().get("status"));
    }

    @ParameterizedTest
    @CsvSource({
            "false, '', https://localhost",
            "true, '', ''",
            "true, /api, /api"
    })
    void currentStateDownloadUrlHonorsRelativeStateDownloadUrls(
            boolean relativeStateDownloadUrls, String apiPathPrefix, String expectedUrlPrefix) throws Exception {
        RemoteTfeService service = remoteTfeService();
        ReflectionTestUtils.setField(service, "apiPathPrefix", apiPathPrefix);
        if (relativeStateDownloadUrls) {
            ReflectionTestUtils.setField(service, "relativeStateDownloadUrls", true);
        }

        Organization org = organization("sample-org");
        org.setId(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        Team adminTeam = team("admins");
        org.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("app", org);
        workspace.setId(UUID.fromString("22222222-2222-2222-2222-222222222222"));
        when(workspaceRepository.findById(workspace.getId())).thenReturn(Optional.of(workspace));
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), workspace.getId().toString()))
                .thenReturn("{\"serial\":7,\"terraform_version\":\"1.12.5\"}".getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateData result = service.getCurrentWorkspaceState(workspace.getId().toString(), user);

        assertNotNull(result);
        String expectedUrl = expectedUrlPrefix + "/tfstate/v1/organization/" + org.getId()
                + "/workspace/" + workspace.getId() + "/state/terraform.tfstate";
        assertEquals(expectedUrl, result.getData().getAttributes().get("hosted-state-download-url"));
    }

    @ParameterizedTest
    @CsvSource({
            "false, '', https://localhost",
            "true, '', ''",
            "true, /api, /api"
    })
    void historyStateDownloadUrlsHonorRelativeStateDownloadUrls(
            boolean relativeStateDownloadUrls, String apiPathPrefix, String expectedUrlPrefix) {
        RemoteTfeService service = remoteTfeService();
        ReflectionTestUtils.setField(service, "apiPathPrefix", apiPathPrefix);
        if (relativeStateDownloadUrls) {
            ReflectionTestUtils.setField(service, "relativeStateDownloadUrls", true);
        }

        Organization org = organization("sample-org");
        org.setId(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        Team adminTeam = team("admins");
        org.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("app", org);
        workspace.setId(UUID.fromString("22222222-2222-2222-2222-222222222222"));
        UUID historyId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        History history = new History();
        history.setId(historyId);
        history.setWorkspace(workspace);
        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));
        when(archiveRepository.findByHistoryAndType(history,
                io.terrakube.api.rs.workspace.history.archive.ArchiveType.RAW)).thenReturn(Optional.empty());
        when(archiveRepository.findByHistoryAndType(history,
                io.terrakube.api.rs.workspace.history.archive.ArchiveType.JSON)).thenReturn(Optional.empty());

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateData result = service.getWorkspaceState(historyId.toString(), user);

        assertNotNull(result);
        String statePath = "/tfstate/v1/organization/" + org.getId()
                + "/workspace/" + workspace.getId() + "/state/terraform.tfstate";
        String jsonStatePath = "/tfstate/v1/organization/" + org.getId()
                + "/workspace/" + workspace.getId() + "/state/" + historyId + ".json";
        assertEquals(expectedUrlPrefix + statePath,
                result.getData().getAttributes().get("hosted-state-download-url"));
        assertEquals(expectedUrlPrefix + jsonStatePath,
                result.getData().getAttributes().get("hosted-json-state-download-url"));
    }

    @Test
    void hostedStateUploadUrlsUseLoopbackBaseFromConfiguredHeader() {
        RemoteTfeService service = remoteTfeService();
        ReflectionTestUtils.setField(service, "cliBaseUrlHeader", "X-Terrakube-Cli-Base-Url");

        Organization sampleOrg = organization("sample-org");
        sampleOrg.setId(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        Team adminTeam = team("admins");
        sampleOrg.setTeam(List.of(adminTeam));
        Workspace workspace = workspace("app", sampleOrg);
        workspace.setId(UUID.fromString("22222222-2222-2222-2222-222222222222"));
        UUID historyId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        History history = new History();
        history.setId(historyId);
        history.setWorkspace(workspace);
        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));

        io.terrakube.api.rs.workspace.history.archive.Archive rawArchive =
                new io.terrakube.api.rs.workspace.history.archive.Archive();
        rawArchive.setId(UUID.fromString("44444444-4444-4444-4444-444444444444"));
        io.terrakube.api.rs.workspace.history.archive.Archive jsonArchive =
                new io.terrakube.api.rs.workspace.history.archive.Archive();
        jsonArchive.setId(UUID.fromString("55555555-5555-5555-5555-555555555555"));
        when(archiveRepository.findByHistoryAndType(history,
                io.terrakube.api.rs.workspace.history.archive.ArchiveType.RAW)).thenReturn(Optional.of(rawArchive));
        when(archiveRepository.findByHistoryAndType(history,
                io.terrakube.api.rs.workspace.history.archive.ArchiveType.JSON)).thenReturn(Optional.of(jsonArchive));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("admins"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("X-Terrakube-Cli-Base-Url", "http://127.0.0.1:3796/api");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            StateData result = service.getWorkspaceState(historyId.toString(), user);

            assertNotNull(result);
            assertEquals("http://127.0.0.1:3796/api/tfstate/v1/archive/44444444-4444-4444-4444-444444444444/terraform.tfstate",
                    result.getData().getAttributes().get("hosted-state-upload-url"));
            assertEquals("http://127.0.0.1:3796/api/tfstate/v1/archive/55555555-5555-5555-5555-555555555555/terraform.json.tfstate",
                    result.getData().getAttributes().get("hosted-json-state-upload-url"));

            org.springframework.mock.web.MockHttpServletRequest requestWithoutHeader =
                    new org.springframework.mock.web.MockHttpServletRequest();
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(requestWithoutHeader));
            StateData resultWithoutHeader = service.getWorkspaceState(historyId.toString(), user);
            assertTrue(resultWithoutHeader.getData().getAttributes().get("hosted-state-upload-url").toString()
                    .startsWith("https://localhost/tfstate/v1/archive/"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @ParameterizedTest
    @CsvSource({"NeverExecuted", "failed", "completed"})
    void localStateUploadUpdatesWorkspaceStatusAndDate(JobStatus previousStatus) {
        Workspace workspace = workspace("local-ws", organization("sample-org"));
        workspace.setExecutionMode(ExecutionMode.local);
        workspace.setLastJobStatus(previousStatus);
        workspace.setLastJobDate(new java.util.Date(0));
        RemoteTfeService service = localStateUploadService(workspace);
        JobStatusPublisher publisher = Mockito.mock(JobStatusPublisher.class);
        ReflectionTestUtils.setField(service, "jobStatusChangeService", new JobStatusChangeService(
                new WorkspaceJobStatusService(jobRepository, workspaceRepository), publisher, jobNotificationTrigger));
        long beforeUpload = System.currentTimeMillis();

        service.createWorkspaceState(workspace.getId().toString(), uploadedState(), currentUser());

        assertEquals(JobStatus.completed, workspace.getLastJobStatus());
        assertTrue(workspace.getLastJobDate().getTime() >= beforeUpload);
        verify(workspaceRepository).updateLastJobStatus(eq(workspace.getId()), eq(JobStatus.completed), any());
        verify(publisher).publish(new JobStatusEvent(7, workspace.getId().toString(), "completed"),
                workspace.getOrganization().getId().toString());
        ArgumentCaptor<Job> job = ArgumentCaptor.forClass(Job.class);
        verify(jobNotificationTrigger).notifyStatusChanged(job.capture());
        assertEquals(JobStatus.completed, job.getValue().getStatus());
        assertEquals(7, job.getValue().getId());
    }

    @Test
    void localStateUploadPreservesAnOlderRunWaitingForApproval() {
        Workspace workspace = workspace("local-ws", organization("sample-org"));
        workspace.setExecutionMode(ExecutionMode.local);
        RemoteTfeService service = localStateUploadService(workspace);
        Job waiting = new Job();
        waiting.setId(3);
        waiting.setStatus(JobStatus.waitingApproval);
        waiting.setUpdatedDate(new java.util.Date(1000));
        when(jobRepository.findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(
                workspace, 7, JobStatus.holdingTheQueue())).thenReturn(Optional.of(waiting));
        ReflectionTestUtils.setField(service, "jobStatusChangeService", new JobStatusChangeService(
                new WorkspaceJobStatusService(jobRepository, workspaceRepository),
                Mockito.mock(JobStatusPublisher.class), jobNotificationTrigger));

        service.createWorkspaceState(workspace.getId().toString(), uploadedState(), currentUser());

        assertEquals(JobStatus.waitingApproval, workspace.getLastJobStatus());
        assertEquals(waiting.getUpdatedDate(), workspace.getLastJobDate());
        verify(workspaceRepository).updateLastJobStatus(eq(workspace.getId()), eq(JobStatus.waitingApproval),
                eq(waiting.getUpdatedDate()));
    }

    @Test
    void failedLocalStateUploadDoesNotPublishSuccessOrUpdateWorkspace() {
        Workspace workspace = workspace("local-ws", organization("sample-org"));
        workspace.setExecutionMode(ExecutionMode.local);
        workspace.setLastJobStatus(JobStatus.NeverExecuted);
        RemoteTfeService service = localStateUploadService(workspace);
        JobStatusChangeService statusChanges = Mockito.mock(JobStatusChangeService.class);
        ReflectionTestUtils.setField(service, "jobStatusChangeService", statusChanges);
        Mockito.doThrow(new IllegalStateException("Storage unavailable")).when(storageTypeService)
                .uploadTerraformStateJson(anyString(), anyString(), anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> service.createWorkspaceState(
                workspace.getId().toString(), uploadedState(), currentUser()));

        assertEquals(JobStatus.NeverExecuted, workspace.getLastJobStatus());
        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
        verify(statusChanges, never()).afterStatusChanged(any());
        verify(jobNotificationTrigger, never()).notifyStatusChanged(any());
    }

    private RemoteTfeService localStateUploadService(Workspace workspace) {
        RemoteTfeService service = spy(remoteTfeService());
        Team admin = team("admin-team");
        workspace.getOrganization().setTeam(List.of(admin));
        when(teamTokenService.getCurrentGroups(any())).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(admin)).thenReturn(true);
        when(workspaceRepository.getReferenceById(workspace.getId())).thenReturn(workspace);
        when(jobRepository.save(any(Job.class))).thenAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            job.setId(7);
            return job;
        });
        when(historyRepository.save(any(History.class))).thenAnswer(invocation -> {
            History history = invocation.getArgument(0);
            history.setId(UUID.randomUUID());
            return history;
        });
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.empty());
        doReturn(new StateData()).when(service).getWorkspaceState(anyString(), any());
        return service;
    }

    private StateData uploadedState() {
        String encoded = java.util.Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8));
        StateModel model = new StateModel();
        model.setAttributes(new HashMap<>(Map.of("state", encoded, "json-state", encoded, "serial", 1)));
        StateData state = new StateData();
        state.setData(model);
        return state;
    }

    @BeforeEach
    void setUpMetrics() {
        outcomes = mock(JobOutcomeMetrics.class);
    }

    private RemoteTfeService remoteTfeService() {
        RemoteTfeService service = remoteTfeServiceWithoutPolicyGuard();
        // A guard that blocks nothing (the default of a mock), so tests that are not about policy go through.
        service.setPolicyApprovalGuard(Mockito.mock(PolicyApprovalGuard.class));
        return service;
    }

    private RemoteTfeService remoteTfeServiceWithoutPolicyGuard() {
        RemoteTfeService service = newRemoteTfeService();
        // Templates that do not destroy, so the rights for a destroy are not in play unless a test is about them.
        io.terrakube.api.plugin.scheduler.job.tcl.TclService tclService =
                Mockito.mock(io.terrakube.api.plugin.scheduler.job.tcl.TclService.class);
        Mockito.lenient().when(tclService.templateDestroys(Mockito.any()))
                .thenReturn(io.terrakube.api.plugin.scheduler.job.tcl.TclService.Destroys.NO);
        ReflectionTestUtils.setField(service, "tclService", tclService);
        ReflectionTestUtils.setField(service, "jobRunRights",
                Mockito.mock(io.terrakube.api.plugin.execution.JobRunRights.class));
        return service;
    }

    private RemoteTfeService newRemoteTfeService() {
        RemoteTfeService service = new RemoteTfeService(jobRepository, contentRepository, organizationRepository, workspaceRepository,
                historyRepository, templateRepository, scheduleJobService, "https://localhost", storageTypeService,
                stepRepository, redisTemplate, 1, tagRepository, workspaceTagRepository, teamTokenService,
                archiveRepository, accessRepository, encryptionService, addressRepository, projectRepository,
                variableRepository, globalVarRepository, rbacService, jobNotificationTrigger,
                projectDefaultTagService, new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(WorkspaceBranchPolicy.class), outcomes);
        var writer = Mockito.mock(io.terrakube.api.plugin.execution.JobCreationWriter.class);
        Mockito.lenient().when(writer.create(any(Job.class))).thenAnswer(call -> jobRepository.save(call.getArgument(0)));
        Mockito.lenient().when(writer.activate(any(Job.class))).thenAnswer(call -> jobRepository.save(call.getArgument(0)));
        ReflectionTestUtils.setField(service, "jobCreationWriter", writer);
        var workspaceWriter = Mockito.mock(
                io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter.class);
        Mockito.lenient().when(workspaceWriter.create(any(Workspace.class)))
                .thenAnswer(call -> workspaceRepository.save(call.getArgument(0)));
        ReflectionTestUtils.setField(service, "workspaceProjectAssignmentWriter", workspaceWriter);
        return service;
    }

    private JwtAuthenticationToken currentUser() {
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "issuer")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    private Organization organization(String name) {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName(name);
        organization.setTeam(Collections.emptyList());
        organization.setWorkspace(Collections.emptyList());
        return organization;
    }

    private Workspace workspace(String name, Organization organization) {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName(name);
        workspace.setOrganization(organization);
        workspace.setTerraformVersion("1.6.0");
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setAccess(Collections.emptyList());
        workspace.setWorkspaceTag(Collections.emptyList());
        return workspace;
    }

    private Tag tag(String name, Organization organization) {
        Tag tag = new Tag();
        tag.setId(UUID.randomUUID());
        tag.setName(name);
        tag.setOrganization(organization);
        return tag;
    }

    private WorkspaceTag workspaceTag(Tag tag) {
        WorkspaceTag workspaceTag = new WorkspaceTag();
        workspaceTag.setId(UUID.randomUUID());
        workspaceTag.setTagId(tag.getId().toString());
        return workspaceTag;
    }

    private Team team(String name) {
        Team team = new Team();
        team.setId(UUID.randomUUID());
        team.setName(name);
        return team;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Boolean> permissions(WorkspaceModel workspaceModel) {
        return (Map<String, Boolean>) workspaceModel.getAttributes().get("permissions");
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_sameWorkspace_returnsTrue() {
        RemoteTfeService service = remoteTfeService();
        String wsId = UUID.randomUUID().toString();
        assertTrue(service.validateWorkspaceIdTokenCanAccessState(wsId, wsId));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_nullIds_returnsFalse() {
        RemoteTfeService service = remoteTfeService();
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(null, UUID.randomUUID().toString()));
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(UUID.randomUUID().toString(), null));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_globalRemoteState_sameOrg_returnsTrue() {
        RemoteTfeService service = remoteTfeService();
        UUID orgId = UUID.randomUUID();
        Organization org = organization("test-org");
        org.setId(orgId);

        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", org);
        targetWs.setId(targetWsId);
        targetWs.setGlobalRemoteState(true);

        UUID consumerWsId = UUID.randomUUID();
        Workspace consumerWs = workspace("consumer", org);
        consumerWs.setId(consumerWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertTrue(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_globalRemoteState_diffOrg_returnsFalse() {
        RemoteTfeService service = remoteTfeService();
        UUID org1Id = UUID.randomUUID();
        Organization org1 = organization("org1");
        org1.setId(org1Id);

        UUID org2Id = UUID.randomUUID();
        Organization org2 = organization("org2");
        org2.setId(org2Id);

        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", org1);
        targetWs.setId(targetWsId);
        targetWs.setGlobalRemoteState(true);

        UUID consumerWsId = UUID.randomUUID();
        Workspace consumerWs = workspace("consumer", org2);
        consumerWs.setId(consumerWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_projectRemoteState_sameProject_returnsTrue() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("org");
        Project project = new Project();
        project.setId(UUID.randomUUID());

        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", org);
        targetWs.setId(targetWsId);
        targetWs.setProject(project);
        targetWs.setGlobalRemoteState(false);
        targetWs.setProjectRemoteState(true);

        UUID consumerWsId = UUID.randomUUID();
        Workspace consumerWs = workspace("consumer", org);
        consumerWs.setId(consumerWsId);
        consumerWs.setProject(project);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertTrue(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_projectRemoteState_differentProject_returnsFalse() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("org");
        Project targetProject = new Project();
        targetProject.setId(UUID.randomUUID());
        Project consumerProject = new Project();
        consumerProject.setId(UUID.randomUUID());

        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", org);
        targetWs.setId(targetWsId);
        targetWs.setProject(targetProject);
        targetWs.setGlobalRemoteState(false);
        targetWs.setProjectRemoteState(true);

        UUID consumerWsId = UUID.randomUUID();
        Workspace consumerWs = workspace("consumer", org);
        consumerWs.setId(consumerWsId);
        consumerWs.setProject(consumerProject);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void projectSharingRequiresMatchingProjectsAndOrganizationsButKeepsIndividualGrants() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("org");
        Project project = new Project();
        project.setId(UUID.randomUUID());
        Workspace target = workspace("target", org);
        target.setGlobalRemoteState(false);
        target.setProjectRemoteState(true);
        target.setProject(project);
        Workspace consumer = workspace("consumer", org);
        consumer.setProject(project);
        when(workspaceRepository.findById(target.getId())).thenReturn(Optional.of(target));
        when(workspaceRepository.findById(consumer.getId())).thenReturn(Optional.of(consumer));

        consumer.setOrganization(organization("different-org"));
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
        consumer.setOrganization(org);
        consumer.setProject(null);
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
        consumer.setProject(project);
        target.setProject(null);
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
        target.setProject(project);
        target.setProjectRemoteState(false);
        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
        target.setProjectRemoteState(true);
        consumer.setProject(null);
        target.setSharedIds(consumer.getId().toString());
        assertTrue(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
        consumer.setProject(project);
        target.setSharedIds(null);
        assertTrue(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
    }

    @Test
    void globalSharingDoesNotGrantExplicitCrossOrganizationConsumer() {
        RemoteTfeService service = remoteTfeService();
        Workspace target = workspace("target", organization("org"));
        Workspace consumer = workspace("consumer", organization("other-org"));
        target.setGlobalRemoteState(true);
        target.setSharedIds(consumer.getId().toString());
        when(workspaceRepository.findById(target.getId())).thenReturn(Optional.of(target));
        when(workspaceRepository.findById(consumer.getId())).thenReturn(Optional.of(consumer));

        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumer.getId().toString(), target.getId().toString()));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_sharedIds_returnsTrue() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", organization("org"));
        targetWs.setId(targetWsId);
        targetWs.setGlobalRemoteState(false);

        UUID consumerWsId = UUID.randomUUID();
        targetWs.setSharedIds(UUID.randomUUID() + "," + consumerWsId + "," + UUID.randomUUID());

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertTrue(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void validateWorkspaceIdTokenCanAccessState_sharedIds_notShared_returnsFalse() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Workspace targetWs = workspace("target", organization("org"));
        targetWs.setId(targetWsId);
        targetWs.setGlobalRemoteState(false);
        targetWs.setSharedIds(UUID.randomUUID().toString());

        UUID consumerWsId = UUID.randomUUID();

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertFalse(service.validateWorkspaceIdTokenCanAccessState(consumerWsId.toString(), targetWsId.toString()));
    }

    @Test
    void validateUserCanOverridePolicy_internalMachineToken_returnsFalse() {
        RemoteTfeService service = remoteTfeService();
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("workspaceId", UUID.randomUUID().toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        JwtAuthenticationToken runnerToken = new JwtAuthenticationToken(jwt);

        assertFalse(service.validateUserCanOverridePolicy(Mockito.mock(io.terrakube.api.rs.policy.PolicyEvaluation.class), runnerToken));
    }

    @Test
    void getWorkspaceState_historyNotFound_returnsNull() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        when(historyRepository.findById(historyId)).thenReturn(Optional.empty());

        assertNull(service.getWorkspaceState(historyId.toString(), currentUser()));
    }

    @Test
    void getWorkspaceState_workspaceExecutor_unauthorized_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        UUID targetWsId = UUID.randomUUID();
        UUID consumerWsId = UUID.randomUUID();

        Organization org = organization("sample-org");
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);
        targetWs.setGlobalRemoteState(false);
        targetWs.setSharedIds(UUID.randomUUID().toString());

        History history = new History();
        history.setId(historyId);
        history.setWorkspace(targetWs);

        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));
        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("workspaceId", consumerWsId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        JwtAuthenticationToken runnerToken = new JwtAuthenticationToken(jwt);

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceState(historyId.toString(), runnerToken));
    }

    @Test
    void getWorkspaceState_workspaceExecutor_authorized_returnsStateData() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        UUID targetWsId = UUID.randomUUID();

        Organization org = organization("sample-org");
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        History history = new History();
        history.setId(historyId);
        history.setWorkspace(targetWs);

        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));
        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("workspaceId", targetWsId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        JwtAuthenticationToken runnerToken = new JwtAuthenticationToken(jwt);

        assertNotNull(service.getWorkspaceState(historyId.toString(), runnerToken));
    }

    @Test
    void getWorkspaceState_executorService_returnsStateData() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        UUID targetWsId = UUID.randomUUID();

        Organization org = organization("sample-org");
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        History history = new History();
        history.setId(historyId);
        history.setWorkspace(targetWs);

        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));

        // GHSA-jh8m-j8wq-fx4j: the token names a job, and that job runs in the workspace
        Job job = new Job();
        job.setId(4242);
        job.setOrganization(org);
        job.setWorkspace(targetWs);
        when(jobRepository.findById(4242)).thenReturn(Optional.of(job));
        ReflectionTestUtils.setField(service, "executorServiceScope", new ExecutorServiceScope(jobRepository));

        assertNotNull(service.getWorkspaceState(historyId.toString(), executorServiceToken("4242")));

        // The token of a job that runs somewhere else, and a token that names no job, read nothing
        Job elsewhere = new Job();
        elsewhere.setId(4243);
        elsewhere.setOrganization(org);
        elsewhere.setWorkspace(workspace("another-ws", org));
        elsewhere.getWorkspace().setId(UUID.randomUUID());
        when(jobRepository.findById(4243)).thenReturn(Optional.of(elsewhere));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> service.getWorkspaceState(historyId.toString(), executorServiceToken("4243")));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> service.getWorkspaceState(historyId.toString(), executorServiceToken(null)));
    }

    private static JwtAuthenticationToken executorServiceToken(String jobId) {
        Jwt.Builder jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("sub", "TerrakubeInternal (EXECUTOR)")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60));
        if (jobId != null) {
            jwt.claim("jobId", jobId);
        }
        return new JwtAuthenticationToken(jwt.build());
    }

    @Test
    void getWorkspaceState_userToken_withManageStatePermission_returnsStateData() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        UUID targetWsId = UUID.randomUUID();

        Organization org = organization("sample-org");
        Team adminTeam = team("admin-team");
        org.setTeam(List.of(adminTeam));

        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        History history = new History();
        history.setId(historyId);
        history.setWorkspace(targetWs);

        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        assertNotNull(service.getWorkspaceState(historyId.toString(), userToken));
    }

    @Test
    void getWorkspaceState_userToken_withoutManageStatePermission_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        UUID targetWsId = UUID.randomUUID();

        Organization org = organization("sample-org");
        Team viewerTeam = team("viewer-team");
        org.setTeam(List.of(viewerTeam));

        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        History history = new History();
        history.setId(historyId);
        history.setWorkspace(targetWs);

        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("viewer-team"));
        when(rbacService.canManageState(viewerTeam)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceState(historyId.toString(), userToken));
    }

    @Test
    void confirmingARunWhoseWorkspaceWasDeletedIsRefusedWithAMessage() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(4410);
        job.setWorkspace(null);
        when(jobRepository.getReferenceById(4410)).thenReturn(job);

        org.springframework.security.access.AccessDeniedException refused = assertThrows(
                org.springframework.security.access.AccessDeniedException.class,
                () -> service.runApply(4410, null));

        assertEquals("The workspace of this run no longer exists", refused.getMessage());
    }

    @Test
    void getCurrentOutputs_userToken_withoutManageStatePermission_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team viewerTeam = team("viewer-team");
        org.setTeam(List.of(viewerTeam));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("viewer-team"));
        when(rbacService.canManageState(viewerTeam)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.getCurrentOutputs(targetWsId.toString(), userToken));
    }

    @Test
    void getCurrentOutputs_userToken_withManageStatePermission_returnsOutputs() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team adminTeam = team("admin-team");
        org.setTeam(List.of(adminTeam));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), targetWsId.toString()))
                .thenReturn("{\"outputs\":{\"foo\":{\"value\":\"bar\",\"type\":\"string\"}}}".getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateOutputs outputs = service.getCurrentOutputs(targetWsId.toString(), userToken);
        assertNotNull(outputs);
        assertEquals(1, outputs.getData().size());
    }

    @Test
    void getCurrentWorkspaceState_userToken_withoutManageStatePermission_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team viewerTeam = team("viewer-team");
        org.setTeam(List.of(viewerTeam));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("viewer-team"));
        when(rbacService.canManageState(viewerTeam)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.getCurrentWorkspaceState(targetWsId.toString(), userToken));
    }

    @Test
    void getWorkspaceRuns_userToken_unauthorized_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team team = team("other-team");
        org.setTeam(List.of(team));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("unrelated-group"));

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceRuns(targetWsId.toString(), userToken));
    }

    // GHSA-jh8m-j8wq-fx4j: an internal token counts as a member of the organization of its job so that it can
    // read it, but it creates nothing there.
    @Test
    void createOrganizationProject_internalTokens_createNothing() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Workspace jobWorkspace = workspace("job-ws", org);
        jobWorkspace.setId(UUID.randomUUID());
        Job job = new Job();
        job.setId(4244);
        job.setOrganization(org);
        job.setWorkspace(jobWorkspace);
        when(jobRepository.findById(4244)).thenReturn(Optional.of(job));
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);
        ReflectionTestUtils.setField(service, "executorServiceScope", new ExecutorServiceScope(jobRepository));

        Jwt runner = Jwt.withTokenValue("token").header("alg", "none")
                .claim("iss", "TerrakubeInternal").claim("sub", "TerrakubeInternal (EXECUTOR)")
                .claim("organizationId", org.getId().toString()).claim("workspaceId", jobWorkspace.getId().toString())
                .claim("jobId", "4244").claim("stepId", UUID.randomUUID().toString())
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();

        assertNull(service.createOrganizationProject("sample-org", null, executorServiceToken("4244")));
        assertNull(service.createOrganizationProject("sample-org", null, new JwtAuthenticationToken(runner)));
        Mockito.verifyNoInteractions(projectRepository);
    }

    // GHSA-jh8m-j8wq-fx4j: a state version is uploaded here by a person. A run keeps its state through the
    // backend of the executor, where a plan step is refused the write; here the runner token of a plan would
    // upload a state for its workspace past that guard and past the approval.
    @Test
    void createWorkspaceState_internalTokens_uploadNothing() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Workspace jobWorkspace = workspace("job-ws", org);
        Job job = new Job();
        job.setId(4245);
        job.setOrganization(org);
        job.setWorkspace(jobWorkspace);
        when(jobRepository.findById(4245)).thenReturn(Optional.of(job));
        when(workspaceRepository.getReferenceById(jobWorkspace.getId())).thenReturn(jobWorkspace);
        ReflectionTestUtils.setField(service, "executorServiceScope", new ExecutorServiceScope(jobRepository));

        String workspaceId = jobWorkspace.getId().toString();
        assertThrows(AccessDeniedException.class,
                () -> service.createWorkspaceState(workspaceId, null, runnerToken(org, jobWorkspace, "4245")));
        assertThrows(AccessDeniedException.class,
                () -> service.createWorkspaceState(workspaceId, null, executorServiceToken("4245")));

        verify(jobRepository, never()).save(any());
        Mockito.verifyNoInteractions(historyRepository, storageTypeService, stepRepository, archiveRepository);
    }

    // An internal token is a member of the organization of its job only as far as reading that organization
    // and its own workspace goes: it does not list what else is in it.
    @Test
    void searchOrganizationProjects_internalTokens_listNothing() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Project project = new Project();
        project.setId(UUID.randomUUID());
        project.setName("payments");
        org.setProject(List.of(project));
        Workspace jobWorkspace = workspace("job-ws", org);
        Job job = new Job();
        job.setId(4246);
        job.setOrganization(org);
        job.setWorkspace(jobWorkspace);
        when(jobRepository.findById(4246)).thenReturn(Optional.of(job));
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);
        ReflectionTestUtils.setField(service, "executorServiceScope", new ExecutorServiceScope(jobRepository));

        assertNull(service.searchOrganizationProjects("sample-org", executorServiceToken("4246")));
        assertNull(service.searchOrganizationProjects("sample-org", runnerToken(org, jobWorkspace, "4246")));

        // A member of the organization still does
        JwtAuthenticationToken member = currentUser();
        when(teamTokenService.getCurrentGroups(member)).thenReturn(List.of("sample-team"));
        assertEquals(1, service.searchOrganizationProjects("sample-org", member).getData().size());
    }

    @Test
    void listTagBindings_internalTokens_onlyForTheWorkspaceOfTheirJob() {
        TagFixture fixture = new TagFixture();
        Workspace jobWorkspace = fixture.workspace("job-ws", "env", "prod");
        Workspace sibling = fixture.workspace("sibling", "env", "dev");
        Job job = new Job();
        job.setId(4247);
        job.setOrganization(fixture.organization);
        job.setWorkspace(jobWorkspace);
        when(jobRepository.findById(4247)).thenReturn(Optional.of(job));
        ReflectionTestUtils.setField(fixture.service, "executorServiceScope", new ExecutorServiceScope(jobRepository));
        JwtAuthenticationToken runner = runnerToken(fixture.organization, jobWorkspace, "4247");

        assertEquals(1, fixture.service.listTagBindings(jobWorkspace.getId().toString(), runner).getData().size());
        assertEquals(1, fixture.service.listTagBindings(jobWorkspace.getId().toString(), executorServiceToken("4247"))
                .getData().size());

        // Another workspace of the same organization
        assertThrows(AccessDeniedException.class,
                () -> fixture.service.listTagBindings(sibling.getId().toString(), runner));
        assertThrows(AccessDeniedException.class,
                () -> fixture.service.listTagBindings(sibling.getId().toString(), executorServiceToken("4247")));
    }

    // Access to one workspace of an organization is not access to the tags of the others
    @Test
    void listTagBindings_workspaceAccess_onlyForThatWorkspace() {
        TagFixture fixture = new TagFixture();
        Workspace granted = fixture.workspace("granted", "env", "prod");
        Workspace other = fixture.workspace("other", "env", "dev");
        Access access = new Access();
        access.setName("workspace-team");
        granted.setAccess(List.of(access));
        when(teamTokenService.getCurrentGroups(fixture.currentUser)).thenReturn(List.of("workspace-team"));

        assertEquals(1, fixture.service.listTagBindings(granted.getId().toString(), fixture.currentUser)
                .getData().size());
        assertThrows(AccessDeniedException.class,
                () -> fixture.service.listTagBindings(other.getId().toString(), fixture.currentUser));
    }

    private static JwtAuthenticationToken runnerToken(Organization organization, Workspace workspace, String jobId) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("token").header("alg", "none")
                .claim("iss", "TerrakubeInternal").claim("sub", "TerrakubeInternal (EXECUTOR)")
                .claim("organizationId", organization.getId().toString())
                .claim("workspaceId", workspace.getId().toString())
                .claim("jobId", jobId).claim("stepId", UUID.randomUUID().toString())
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build());
    }

    @Test
    void getRunsQueue_userToken_notMemberOfOrg_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));

        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("unrelated-group"));

        assertThrows(AccessDeniedException.class, () -> service.getRunsQueue("sample-org", userToken));
    }

    @Test
    void getPlan_userToken_unauthorized_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        int planId = 555;
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(UUID.randomUUID());

        Job job = new Job();
        job.setId(planId);
        job.setWorkspace(targetWs);
        job.setOrganization(org);

        when(jobRepository.findById(planId)).thenReturn(Optional.of(job));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("unrelated-group"));

        assertThrows(AccessDeniedException.class, () -> service.getPlan(planId, userToken));
    }

    @Test
    void getApply_userToken_unauthorized_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        int applyId = 666;
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(UUID.randomUUID());

        Job job = new Job();
        job.setId(applyId);
        job.setWorkspace(targetWs);
        job.setOrganization(org);

        when(jobRepository.findById(applyId)).thenReturn(Optional.of(job));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("unrelated-group"));

        assertThrows(AccessDeniedException.class, () -> service.getApply(applyId, userToken));
    }

    @Test
    void getWorkspaceStateConsumers_userToken_unauthorized_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("unrelated-group"));

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceStateConsumers(targetWsId.toString(), userToken));
    }

    @Test
    void getWorkspaceStateConsumers_projectRemoteState_includesProjectWorkspaces() {
        RemoteTfeService service = remoteTfeService();
        UUID targetWsId = UUID.randomUUID();
        UUID consumerWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Team orgTeam = team("sample-team");
        org.setTeam(List.of(orgTeam));
        Project project = new Project();
        project.setId(UUID.randomUUID());

        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);
        targetWs.setProject(project);
        targetWs.setGlobalRemoteState(false);
        targetWs.setProjectRemoteState(true);

        Workspace consumerWs = workspace("consumer-ws", org);
        consumerWs.setId(consumerWsId);
        consumerWs.setProject(project);
        Workspace individualWs = workspace("individual-ws", org);
        targetWs.setSharedIds(consumerWsId + "," + individualWs.getId());

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findAllByProject_Id(project.getId())).thenReturn(List.of(targetWs, consumerWs));
        when(workspaceRepository.getReferenceById(consumerWsId)).thenReturn(consumerWs);
        when(workspaceRepository.getReferenceById(individualWs.getId())).thenReturn(individualWs);
        when(workspaceRepository.getByOrganizationNameAndName("sample-org", "consumer-ws")).thenReturn(consumerWs);
        when(workspaceRepository.getByOrganizationNameAndName("sample-org", "individual-ws")).thenReturn(individualWs);
        when(jobRepository.findFirstByWorkspaceAndStatusInOrderByIdAsc(any(), anyList())).thenReturn(Optional.empty());

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("sample-team"));
        // An organization team sees a workspace in a project only when it may manage workspaces.
        when(rbacService.canManageWorkspace(orgTeam)).thenReturn(true);

        var result = service.getWorkspaceStateConsumers(targetWsId.toString(), userToken);

        assertEquals(2, result.getData().size());
        assertEquals(consumerWsId.toString(), result.getData().get(0).getId());
        assertEquals(individualWs.getId().toString(), result.getData().get(1).getId());
        verify(workspaceRepository).findAllByProject_Id(project.getId());
    }

    @Test
    void getCurrentOutputs_userWithProjectAccessManageState_returnsOutputs() {
        RemoteTfeService service = remoteTfeService();
        MembershipService membershipService = Mockito.mock(MembershipService.class);
        ReflectionTestUtils.setField(service, "membershipService", membershipService);

        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        Project project = new Project();
        project.setId(UUID.randomUUID());
        ProjectAccess projectAccess = new ProjectAccess();
        project.setProjectAccess(List.of(projectAccess));
        targetWs.setProject(project);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), targetWsId.toString()))
                .thenReturn("{\"outputs\":{\"db_password\":{\"value\":\"secret123\",\"sensitive\":true,\"type\":\"string\"}}}".getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("project-team"));
        when(membershipService.checkProjectMembership(Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(true);

        StateOutputs outputs = service.getCurrentOutputs(targetWsId.toString(), userToken);
        assertNotNull(outputs);
        assertEquals(1, outputs.getData().size());
        assertEquals("db_password", outputs.getData().get(0).getAttributes().get("name"));
        assertEquals("secret123", outputs.getData().get(0).getAttributes().get("value"));
    }

    @Test
    void getCurrentOutputs_userWithProjectAccessWithoutManageState_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        MembershipService membershipService = Mockito.mock(MembershipService.class);
        ReflectionTestUtils.setField(service, "membershipService", membershipService);

        UUID targetWsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Workspace targetWs = workspace("target-ws", org);
        targetWs.setId(targetWsId);

        Project project = new Project();
        project.setId(UUID.randomUUID());
        ProjectAccess projectAccess = new ProjectAccess();
        project.setProjectAccess(List.of(projectAccess));
        targetWs.setProject(project);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("read-only-project-team"));
        when(membershipService.checkProjectMembership(Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.getCurrentOutputs(targetWsId.toString(), userToken));
    }

    @Test
    void getStateVersionOutput_resolvesTheIdOfASensitiveListedOutput() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team adminTeam = team("admin-team");
        org.setTeam(List.of(adminTeam));
        Workspace targetWs = workspace("target-ws", org);

        when(workspaceRepository.findById(targetWs.getId())).thenReturn(Optional.of(targetWs));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), targetWs.getId().toString()))
                .thenReturn("""
                        {"outputs":{
                          "db_password":{"value":"secret123","sensitive":true,"type":"string"},
                          "ports":{"value":[80,443],"sensitive":true,"type":["list","number"]}}}
                        """.getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        StateOutputs outputs = service.getCurrentOutputs(targetWs.getId().toString(), userToken);
        assertEquals(2, outputs.getData().size());
        for (OutputData listed : outputs.getData()) {
            StateOutput read = service.getStateVersionOutput(listed.getId(), userToken);
            assertNotNull(read);
            assertEquals(listed.getId(), read.getData().getId());
            assertEquals("state-version-outputs", read.getData().getType());
            assertEquals(listed.getAttributes(), read.getData().getAttributes());
        }

        StateOutput ports = service.getStateVersionOutput(
                RemoteTfeService.stateVersionOutputId(targetWs.getId().toString(), "ports"), userToken);
        assertEquals(List.of(80, 443), ports.getData().getAttributes().get("value"));
        assertEquals(List.of("list", "number"), ports.getData().getAttributes().get("detailed-type"));
        assertEquals(true, ports.getData().getAttributes().get("sensitive"));
    }

    @Test
    void getCurrentOutputs_keepsThePrimitiveTypeOfEachOutputInDetailedType() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team adminTeam = team("admin-team");
        org.setTeam(List.of(adminTeam));
        Workspace targetWs = workspace("target-ws", org);

        when(workspaceRepository.findById(targetWs.getId())).thenReturn(Optional.of(targetWs));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), targetWs.getId().toString()))
                .thenReturn("""
                        {"outputs":{
                          "name":{"value":"app","type":"string"},
                          "replicas":{"value":3,"type":"number"},
                          "enabled":{"value":true,"type":"bool"}}}
                        """.getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        Map<Object, Object> detailedTypes = new HashMap<>();
        service.getCurrentOutputs(targetWs.getId().toString(), userToken).getData().forEach(output ->
                detailedTypes.put(output.getAttributes().get("name"), output.getAttributes().get("detailed-type")));
        assertEquals(Map.of("name", "string", "replicas", "number", "enabled", "bool"), detailedTypes);
    }

    @Test
    void getStateVersionOutput_returnsNullForAnUnknownOutputOrId() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team adminTeam = team("admin-team");
        org.setTeam(List.of(adminTeam));
        Workspace targetWs = workspace("target-ws", org);

        when(workspaceRepository.findById(targetWs.getId())).thenReturn(Optional.of(targetWs));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), targetWs.getId().toString()))
                .thenReturn("{\"outputs\":{\"foo\":{\"value\":\"bar\",\"type\":\"string\"}}}".getBytes(StandardCharsets.UTF_8));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("admin-team"));
        when(rbacService.canManageState(adminTeam)).thenReturn(true);

        String workspaceId = targetWs.getId().toString();
        assertNull(service.getStateVersionOutput(RemoteTfeService.stateVersionOutputId(workspaceId, "missing"), userToken));
        assertNull(service.getStateVersionOutput(RemoteTfeService.stateVersionOutputId(UUID.randomUUID().toString(), "foo"), userToken));
        assertNull(service.getStateVersionOutput(RemoteTfeService.stateVersionOutputId("not-a-uuid", "foo"), userToken));
        assertNull(service.getStateVersionOutput(UUID.randomUUID().toString(), userToken));
        assertNull(service.getStateVersionOutput("wsout-%%%", userToken));
        assertNull(service.getStateVersionOutput("wsout-", userToken));
    }

    @Test
    void getStateVersionOutput_withoutManageStatePermission_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team viewerTeam = team("viewer-team");
        org.setTeam(List.of(viewerTeam));
        Workspace targetWs = workspace("target-ws", org);

        when(workspaceRepository.findById(targetWs.getId())).thenReturn(Optional.of(targetWs));

        JwtAuthenticationToken userToken = currentUser();
        when(teamTokenService.getCurrentGroups(userToken)).thenReturn(List.of("viewer-team"));
        when(rbacService.canManageState(viewerTeam)).thenReturn(false);

        String outputId = RemoteTfeService.stateVersionOutputId(targetWs.getId().toString(), "db_password");
        assertThrows(AccessDeniedException.class, () -> service.getStateVersionOutput(outputId, userToken));
        assertThrows(AccessDeniedException.class, () -> service.getStateVersionOutput(outputId, null));
        Mockito.verifyNoInteractions(storageTypeService);
    }

    @Test
    void stateVersionOutputId_roundTripsAnyOutputNameUsingOnlyGoTfeIdCharacters() {
        String workspaceId = UUID.randomUUID().toString();
        for (String name : List.of("db_password", "endpoint-url", "名前", "a:b")) {
            String id = RemoteTfeService.stateVersionOutputId(workspaceId, name);
            assertTrue(id.matches("^[a-zA-Z0-9\\-._]+$"), id);
            assertArrayEquals(new String[] { workspaceId, name }, RemoteTfeService.parseStateVersionOutputId(id));
        }
    }

    @Test
    void findJob_whenJobDoesNotExist_returnsNull() {
        RemoteTfeService service = remoteTfeService();
        when(jobRepository.findById(99999)).thenReturn(Optional.empty());

        JwtAuthenticationToken userToken = currentUser();
        assertNull(service.getPlan(99999, userToken));
    }

    @Test
    void findWorkspace_whenWorkspaceDoesNotExist_returnsEmptyList() {
        RemoteTfeService service = remoteTfeService();
        UUID missingId = UUID.randomUUID();
        when(workspaceRepository.findById(missingId)).thenReturn(Optional.empty());

        JwtAuthenticationToken userToken = currentUser();
        io.terrakube.api.plugin.state.model.runs.RunsDataList runs = service.getWorkspaceRuns(missingId.toString(), userToken);
        assertNotNull(runs);
        assertTrue(runs.getData().isEmpty());
    }

    @Test
    void getPlanLogs_validCapabilityTokenWithExpiry_returnsLogs() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(123);
        job.setStatus(JobStatus.running);
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        long issuedAt = System.currentTimeMillis() - 60_000;
        when(encryptionService.decrypt("valid-token")).thenReturn("123|" + issuedAt);
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("123", Map.of("output", "Plan: 1 to add."))));

        String logs = new String(service.getPlanLogs("valid-token", 0, 1000), StandardCharsets.UTF_8);
        assertTrue(logs.contains("Plan: 1 to add."));
    }

    @Test
    void getPlanLogs_runningJobWithIssueTimeOlderThanWindow_returnsLogs() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(124);
        job.setStatus(JobStatus.running);
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        long threeHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        when(encryptionService.decrypt("long-running-token")).thenReturn("124|" + threeHoursAgo);
        when(jobRepository.findById(124)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("124", Map.of("output", "Still running after 3h"))));

        String logs = new String(service.getPlanLogs("long-running-token", 0, 1000), StandardCharsets.UTF_8);
        assertTrue(logs.contains("Still running after 3h"));
    }

    @Test
    void getPlanLogs_completedJobWithinPostCompletionWindow_returnsLogs() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(125);
        job.setStatus(JobStatus.completed);
        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10)));
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        long threeHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        when(encryptionService.decrypt("recent-finish-token")).thenReturn("125|" + threeHoursAgo);
        when(jobRepository.findById(125)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("125", Map.of("output", "Apply complete!"))));

        String logs = new String(service.getPlanLogs("recent-finish-token", 0, 1000), StandardCharsets.UTF_8);
        assertTrue(logs.contains("Apply complete!"));
    }

    @Test
    void getPlanLogs_completedJobWithFreshlyIssuedToken_returnsLogs() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(129);
        job.setStatus(JobStatus.completed);
        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(5)));
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        long oneMinuteAgo = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(1);
        when(encryptionService.decrypt("fresh-token-old-job")).thenReturn("129|" + oneMinuteAgo);
        when(jobRepository.findById(129)).thenReturn(Optional.of(job));

        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("129", Map.of("output", "Historical run logs"))));

        String logs = new String(service.getPlanLogs("fresh-token-old-job", 0, 1000), StandardCharsets.UTF_8);
        assertTrue(logs.contains("Historical run logs"));
    }

    @Test
    void getPlanLogs_completedJobWithAgedReissuedToken_throwsGone410() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(130);
        job.setStatus(JobStatus.completed);
        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(5)));

        long seventyMinutesAgo = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(70);
        when(encryptionService.decrypt("aged-reissued-token")).thenReturn("130|" + seventyMinutesAgo);
        when(jobRepository.findById(130)).thenReturn(Optional.of(job));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("aged-reissued-token", 0, 1000));
        assertEquals(HttpStatus.GONE, exception.getStatusCode());
    }

    @Test
    void getPlanLogs_nonActiveOrUnknownStatuses_enforceExpiryWindow() {
        RemoteTfeService service = remoteTfeService();
        long thirtyHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(30);
        when(encryptionService.decrypt("stale-status-token")).thenReturn("131|" + thirtyHoursAgo);

        for (JobStatus status : new JobStatus[] {null, JobStatus.unknown, JobStatus.notExecuted, JobStatus.NeverExecuted}) {
            Job job = new Job();
            job.setId(131);
            job.setStatus(status);
            job.setUpdatedDate(new Date(thirtyHoursAgo));
            when(jobRepository.findById(131)).thenReturn(Optional.of(job));

            ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                    () -> service.getPlanLogs("stale-status-token", 0, 1000));
            assertEquals(HttpStatus.GONE, exception.getStatusCode());
        }
    }

    @Test
    void getPlanLogs_expiredCapabilityToken_throwsGone410() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(123);
        job.setStatus(JobStatus.completed);
        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(70)));

        long threeHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        when(encryptionService.decrypt("expired-token")).thenReturn("123|" + threeHoursAgo);
        when(jobRepository.findById(123)).thenReturn(Optional.of(job));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("expired-token", 0, 1000));
        assertEquals(HttpStatus.GONE, exception.getStatusCode());
        assertEquals("Log read URL has expired", exception.getReason());
    }

    @Test
    void getPlanLogs_completedJobWithoutUpdatedDateFallsBackToIssuedAt() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(126);
        job.setStatus(JobStatus.completed);
        job.setUpdatedDate(null);

        long twoHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        when(encryptionService.decrypt("expired-fallback-token")).thenReturn("126|" + twoHoursAgo);
        when(jobRepository.findById(126)).thenReturn(Optional.of(job));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("expired-fallback-token", 0, 1000));
        assertEquals(HttpStatus.GONE, exception.getStatusCode());
        assertEquals("Log read URL has expired", exception.getReason());
    }

    @Test
    void getPlanLogs_customExpiryMinutesWindow_enforcedAfterCompletion() {
        RemoteTfeService service = remoteTfeService();
        service.setLogReadUrlExpiryMinutes(30);

        Job job = new Job();
        job.setId(127);
        job.setStatus(JobStatus.failed);
        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(45)));

        long twoHoursAgo = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        when(encryptionService.decrypt("custom-window-token")).thenReturn("127|" + twoHoursAgo);
        when(jobRepository.findById(127)).thenReturn(Optional.of(job));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("custom-window-token", 0, 1000));
        assertEquals(HttpStatus.GONE, exception.getStatusCode());
    }

    @Test
    void getPlanLogs_malformedExpiry_throwsForbidden403() {
        RemoteTfeService service = remoteTfeService();
        when(encryptionService.decrypt("bad-token")).thenReturn("123|not-a-timestamp");

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("bad-token", 0, 1000));
        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
        assertEquals("Invalid log token", exception.getReason());
    }

    @Test
    void getPlanLogs_malformedJobId_throwsForbidden403() {
        RemoteTfeService service = remoteTfeService();
        when(encryptionService.decrypt("bad-job-token")).thenReturn("not-an-int|12345");

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("bad-job-token", 0, 1000));
        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
        assertEquals("Invalid log token", exception.getReason());
    }

    @Test
    void getPlanLogs_decryptionFailure_throwsForbidden403() {
        RemoteTfeService service = remoteTfeService();
        when(encryptionService.decrypt("tampered-token")).thenThrow(new RuntimeException("Decryption failed"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("tampered-token", 0, 1000));
        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
        assertEquals("Invalid log token", exception.getReason());
    }

    @Test
    void getPlanLogs_default60MinuteWindow_acceptsWithin50MinutesAndRejectsAfter70Minutes() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(128);
        job.setStatus(JobStatus.completed);
        Step planStep = new Step();
        planStep.setId(UUID.randomUUID());
        planStep.setStepNumber(100);
        job.setStep(List.of(planStep));

        long issuedAt = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        when(encryptionService.decrypt("default-window-token")).thenReturn("128|" + issuedAt);
        when(jobRepository.findById(128)).thenReturn(Optional.of(job));

        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(50)));
        StreamOperations<String, String, String> streamOperations = Mockito.mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.read(any(StreamOffset.class)))
                .thenReturn(List.of(MapRecord.create("128", Map.of("output", "Within 60m window"))));
        String logs = new String(service.getPlanLogs("default-window-token", 0, 1000), StandardCharsets.UTF_8);
        assertTrue(logs.contains("Within 60m window"));

        job.setUpdatedDate(new Date(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(70)));
        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.getPlanLogs("default-window-token", 0, 1000));
        assertEquals(HttpStatus.GONE, exception.getStatusCode());
    }

    @Test
    void buildLogCapabilityToken_incorporatesConfiguredExpiry() {
        RemoteTfeService service = remoteTfeService();
        service.setLogReadUrlExpiryMinutes(120);

        Job job = new Job();
        job.setId(555);
        Organization organization = organization("sample-org");
        Team adminTeam = team("admins");
        organization.setTeam(List.of(adminTeam));
        Workspace ws = workspace("sample-ws", organization);
        job.setOrganization(organization);
        job.setWorkspace(ws);
        job.setStatus(JobStatus.completed);

        when(jobRepository.findById(555)).thenReturn(Optional.of(job));
        when(encryptionService.encrypt(Mockito.argThat(s -> {
            if (s == null || !s.startsWith("555|")) return false;
            long issuedAt = Long.parseLong(s.split("\\|")[1]);
            long ageMillis = Math.abs(System.currentTimeMillis() - issuedAt);
            return ageMillis < 10_000;
        }))).thenReturn("encrypted-token-with-issued-at");

        JwtAuthenticationToken token = currentUser();
        when(teamTokenService.getCurrentGroups(token)).thenReturn(List.of("admins"));
        when(rbacService.canManageWorkspace(Mockito.any(Team.class))).thenReturn(true);
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(organization);

        var plan = service.getPlan(555, token);
        assertNotNull(plan);
        assertTrue(plan.getData().getAttributes().get("log-read-url").toString().contains("encrypted-token-with-issued-at"));

        service.setLogReadUrlExpiryMinutes(0);
        when(encryptionService.encrypt("555")).thenReturn("encrypted-token-no-expiry");
        var legacyPlan = service.getPlan(555, token);
        assertTrue(legacyPlan.getData().getAttributes().get("log-read-url").toString().contains("encrypted-token-no-expiry"));
    }

    @Test
    void logReadUrlUsesLoopbackBaseFromConfiguredHeader() {
        RemoteTfeService service = remoteTfeService();
        service.setLogReadUrlExpiryMinutes(0);
        ReflectionTestUtils.setField(service, "cliBaseUrlHeader", "X-Terrakube-Cli-Base-Url");

        Job job = new Job();
        job.setId(556);
        Organization sampleOrg = organization("sample-org");
        Team adminTeam = team("admins");
        sampleOrg.setTeam(List.of(adminTeam));
        Workspace ws = workspace("sample-ws", sampleOrg);
        job.setOrganization(sampleOrg);
        job.setWorkspace(ws);
        job.setStatus(JobStatus.completed);

        when(jobRepository.findById(556)).thenReturn(Optional.of(job));
        when(encryptionService.encrypt("556")).thenReturn("deterministic-encrypted-token");

        JwtAuthenticationToken token = currentUser();
        when(teamTokenService.getCurrentGroups(token)).thenReturn(List.of("admins"));
        when(rbacService.canManageWorkspace(Mockito.any(Team.class))).thenReturn(true);
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(sampleOrg);

        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            request.addHeader("X-Terrakube-Cli-Base-Url", "http://127.0.0.1:3796/api/");
            assertEquals("http://127.0.0.1:3796/api/remote/tfe/v2/plans/logs/deterministic-encrypted-token",
                    service.getPlan(556, token).getData().getAttributes().get("log-read-url"));

            org.springframework.mock.web.MockHttpServletRequest evil = new org.springframework.mock.web.MockHttpServletRequest();
            evil.addHeader("X-Terrakube-Cli-Base-Url", "https://attacker.example/api");
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(evil));
            assertEquals("https://localhost/remote/tfe/v2/plans/logs/deterministic-encrypted-token",
                    service.getPlan(556, token).getData().getAttributes().get("log-read-url"));

            ReflectionTestUtils.setField(service, "cliBaseUrlHeader", "");
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            assertEquals("https://localhost/remote/tfe/v2/plans/logs/deterministic-encrypted-token",
                    service.getPlan(556, token).getData().getAttributes().get("log-read-url"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "http://127.0.0.1:3791/api, http://127.0.0.1:3791/api",
            "http://localhost:8080/, http://localhost:8080",
            "https://[::1]:9000/api, https://[::1]:9000/api",
            "https://terrakube.example.com/api, ''",
            "http://127.0.0.1.attacker.example/api, ''",
            "ftp://127.0.0.1/api, ''",
            "http://user@127.0.0.1/api, ''",
            "http://127.0.0.1/api?x=1, ''"
    })
    void loopbackBaseUrlAcceptsOnlyLoopbackHttp(String header, String expected) {
        assertEquals(expected, RemoteTfeService.loopbackBaseUrl(header).orElse(""));
    }

    @Test
    void orgMember_canReadQueue_returnsRunsQueue() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        when(jobRepository.findAllByOrganizationNameAndStatusInOrderByIdAsc(Mockito.eq("sample-org"), anyList()))
                .thenReturn(Collections.emptyList());

        var queue = service.getRunsQueue("sample-org", user);
        assertNotNull(queue);
    }

    @Test
    void runsQueue_positionCountsOnlyTheRunsAheadForTheSameExecutor() {
        RemoteTfeService service = spy(remoteTfeService());
        ReflectionTestUtils.setField(service, "reconciliationProperties",
                new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties());
        List<Integer> positions = queuePositions(service,
                Map.of(1, "agent:down", 2, "agent:down", 3, "default", 4, "agent:down"));

        // Run 3 goes to another executor than the runs before it, so nothing is ahead of it. The
        // others count the runs ahead plus the executor replicas the capacity endpoint reports as
        // running (1 here), since the CLI prints position minus that count.
        assertEquals(List.of(0, 2, 0, 3), positions);
    }

    @Test
    void runsQueue_withOneGlobalQueueEveryEarlierRunIsAhead() {
        RemoteTfeService service = spy(remoteTfeService());
        io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties global =
                new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties();
        global.setPerTargetFifoEnabled(false);
        ReflectionTestUtils.setField(service, "reconciliationProperties", global);

        List<Integer> positions = queuePositions(service, Map.of());

        assertEquals(List.of(0, 2, 3, 4), positions);
        verify(jobRepository, never()).findExecutorTargets(anyList());
    }

    @Test
    void runsQueue_fallsBackToOneQueueWhenTheTargetsCannotBeRead() {
        RemoteTfeService service = spy(remoteTfeService());
        ReflectionTestUtils.setField(service, "reconciliationProperties",
                new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties());
        when(jobRepository.findExecutorTargets(anyList()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("too many parameters"));

        assertEquals(List.of(0, 2, 3, 4), queuePositions(service, null));
    }

    private List<Integer> queuePositions(RemoteTfeService service, Map<Integer, String> targets) {
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);
        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);
        Workspace ws = workspace("sample-ws", org);
        List<Job> jobs = new java.util.ArrayList<>();
        for (int id = 1; id <= 4; id++) {
            Job job = new Job();
            job.setId(id);
            job.setWorkspace(ws);
            job.setOrganization(org);
            jobs.add(job);
        }
        when(jobRepository.findAllByOrganizationNameAndStatusInOrderByIdAsc(Mockito.eq("sample-org"), anyList()))
                .thenReturn(jobs);
        if (targets != null) {
            Mockito.lenient().when(jobRepository.findExecutorTargets(List.of(1, 2, 3, 4))).thenReturn(targets);
        }
        doReturn(true).when(service).validateUserViewWorkspace(any(), any());
        Mockito.doAnswer(call -> {
            RunsModel model = new RunsModel();
            model.setId(String.valueOf((int) call.getArgument(0)));
            model.setAttributes(new HashMap<>());
            RunsData data = new RunsData();
            data.setData(model);
            return data;
        }).when(service).getRun(Mockito.anyInt(), any(), any());

        return service.getRunsQueue("sample-org", user).getData().stream()
                .map(run -> (Integer) run.getAttributes().get("position-in-queue"))
                .toList();
    }

    @Test
    void orgMember_canReadWorkspaceRuns_returnsWorkspaceRuns() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace ws = workspace("sample-ws", org);
        when(workspaceRepository.findById(ws.getId())).thenReturn(Optional.of(ws));

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        when(jobRepository.findAllByWorkspaceAndStatusInOrderByIdDesc(Mockito.eq(ws), anyList()))
                .thenReturn(Collections.emptyList());

        var runs = service.getWorkspaceRuns(ws.getId().toString(), user);
        assertNotNull(runs);
    }

    @Test
    void orgMember_canReadPlanAndApply_returnsData() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team team = team("sample-team");
        org.setTeam(List.of(team));
        Workspace ws = workspace("sample-ws", org);
        Job job = new Job();
        job.setId(881);
        job.setOrganization(org);
        job.setWorkspace(ws);
        job.setStatus(JobStatus.completed);

        when(jobRepository.findById(881)).thenReturn(Optional.of(job));
        when(encryptionService.encrypt(Mockito.startsWith("881"))).thenReturn("enc-token");

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("sample-team"));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        var plan = service.getPlan(881, user);
        assertNotNull(plan);

        var apply = service.getApply(881, user);
        assertNotNull(apply);
    }

    @Test
    void workspaceAccessUser_canReadWorkspaceRunsPlanApplyOutputs() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Workspace ws = workspace("sample-ws", org);
        Access access = new Access();
        access.setName("workspace-viewers");
        access.setManageState(true);
        ws.setAccess(List.of(access));

        when(workspaceRepository.findById(ws.getId())).thenReturn(Optional.of(ws));
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), ws.getId().toString()))
                .thenReturn("{\"outputs\":{}}".getBytes(StandardCharsets.UTF_8));

        Job job = new Job();
        job.setId(882);
        job.setOrganization(org);
        job.setWorkspace(ws);
        job.setStatus(JobStatus.completed);
        when(jobRepository.findById(882)).thenReturn(Optional.of(job));
        when(encryptionService.encrypt(Mockito.startsWith("882"))).thenReturn("enc-token");

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("workspace-viewers"));
        when(rbacService.canManageState(access)).thenReturn(true);

        var runs = service.getWorkspaceRuns(ws.getId().toString(), user);
        assertNotNull(runs);

        var plan = service.getPlan(882, user);
        assertNotNull(plan);

        var apply = service.getApply(882, user);
        assertNotNull(apply);

        var outputs = service.getCurrentOutputs(ws.getId().toString(), user);
        assertNotNull(outputs);
    }

    @Test
    void nullUser_allMethodsFailClosed_throwAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID wsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Workspace ws = workspace("sample-ws", org);
        ws.setId(wsId);
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(ws));
        when(organizationRepository.getOrganizationByName("sample-org")).thenReturn(org);

        Job job = new Job();
        job.setId(777);
        job.setOrganization(org);
        job.setWorkspace(ws);
        when(jobRepository.findById(777)).thenReturn(Optional.of(job));

        assertThrows(AccessDeniedException.class, () -> service.getRunsQueue("sample-org", null));
        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceRuns(wsId.toString(), null));
        assertThrows(AccessDeniedException.class, () -> service.getPlan(777, null));
        assertThrows(AccessDeniedException.class, () -> service.getApply(777, null));
        assertThrows(AccessDeniedException.class, () -> service.getCurrentOutputs(wsId.toString(), null));
        assertThrows(AccessDeniedException.class, () -> service.getCurrentWorkspaceState(wsId.toString(), null));
        assertThrows(AccessDeniedException.class, () -> service.getRun(777, null, null));
        assertThrows(AccessDeniedException.class, () -> service.authorizeStateRead(ws, null));
        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceState(UUID.randomUUID().toString(), null));
        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceStateConsumers(wsId.toString(), null));
    }

    @Test
    void authorizeStateRead_nullUser_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Workspace ws = workspace("sample-ws", org);

        assertThrows(AccessDeniedException.class, () -> service.authorizeStateRead(ws, null));
    }

    @Test
    void getWorkspaceState_nullUser_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID historyId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Workspace ws = workspace("sample-ws", org);
        History history = new History();
        history.setId(historyId);
        history.setWorkspace(ws);
        when(historyRepository.findById(historyId)).thenReturn(Optional.of(history));

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceState(historyId.toString(), null));
    }

    @Test
    void getWorkspaceStateConsumers_nullUser_throwsAccessDeniedException() {
        RemoteTfeService service = remoteTfeService();
        UUID wsId = UUID.randomUUID();
        Organization org = organization("sample-org");
        Workspace ws = workspace("sample-ws", org);
        ws.setId(wsId);
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(ws));

        assertThrows(AccessDeniedException.class, () -> service.getWorkspaceStateConsumers(wsId.toString(), null));
    }

    @Test
    void discardingARunWhoseWorkspaceWasDeletedIsRefusedWithAMessage() {
        RemoteTfeService service = remoteTfeService();
        Job job = new Job();
        job.setId(4411);
        job.setWorkspace(null);
        when(jobRepository.getReferenceById(4411)).thenReturn(job);

        AccessDeniedException refused = assertThrows(
                AccessDeniedException.class,
                () -> service.runDiscard(4411, currentUser()));

        assertEquals("The workspace of this run no longer exists", refused.getMessage());
        verify(jobRepository, never()).save(any(Job.class));
    }

    @Test
    void planOnlyUsersCannotDiscardRuns() {
        RemoteTfeService service = remoteTfeService();
        Organization org = organization("sample-org");
        Team planners = team("planners");
        org.setTeam(List.of(planners));
        Workspace workspace = workspace("sample", org);

        Job job = new Job();
        job.setId(4412);
        job.setOrganization(org);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.waitingApproval);
        when(jobRepository.getReferenceById(4412)).thenReturn(job);

        JwtAuthenticationToken user = currentUser();
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("planners"));
        when(rbacService.canApproveJob(planners)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.runDiscard(4412, user));
        assertEquals(JobStatus.waitingApproval, job.getStatus());
        verify(jobRepository, never()).save(any(Job.class));
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"completed", "noChanges", "rejected", "cancelled", "failed", "notExecuted", "NeverExecuted", "unknown"})
    void nonActiveRunsCannotBeDiscarded(JobStatus terminalStatus) {
        RemoteTfeService service = remoteTfeService();
        Job job = jobWaitingAtTheApprovalStep(terminalStatus);
        job.setId(4413);
        when(jobRepository.getReferenceById(4413)).thenReturn(job);
        JwtAuthenticationToken user = approverOf(job);

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class, () -> service.runDiscard(4413, user));

        assertEquals(HttpStatus.CONFLICT, thrown.getStatusCode());
        assertEquals(terminalStatus, job.getStatus());
        verify(jobRepository, never()).save(any(Job.class));
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"pending", "queue", "running", "waitingApproval", "approved"})
    void activeRunsCanBeDiscardedByAnApprover(JobStatus activeStatus) {
        RemoteTfeService service = spy(remoteTfeService());
        Job job = jobWaitingAtTheApprovalStep(activeStatus);
        job.setId(4414);
        when(jobRepository.getReferenceById(4414)).thenReturn(job);
        when(jobRepository.save(job)).thenReturn(job);
        JwtAuthenticationToken user = approverOf(job);
        doReturn(null).when(service).getRun(4414, null, user);

        service.runDiscard(4414, user);

        assertEquals(JobStatus.cancelled, job.getStatus());
        verify(jobRepository).save(job);
        verify(outcomes).afterWrite(job, activeStatus);
        verify(jobNotificationTrigger).notifyStatusChanged(job);
    }

    @Test
    void remoteReaderNeedsMatchingOrganizationAndSharingAtLookupAndVersionRead() throws Exception {
        var service = remoteTfeService();
        var org = organization("sample");
        var producer = workspace("producer", org);
        producer.setGlobalRemoteState(false);
        String consumer = UUID.randomUUID().toString();
        when(organizationRepository.getOrganizationByName("sample")).thenReturn(org);
        when(organizationRepository.getOrganizationByName("other")).thenReturn(organization("other"));
        when(workspaceRepository.getByOrganizationNameAndName("sample", "producer")).thenReturn(producer);
        when(workspaceRepository.findById(producer.getId())).thenReturn(Optional.of(producer));
        var reader = new JwtAuthenticationToken(Jwt.withTokenValue("token").header("alg", "none")
                .claim("iss", "TerrakubeInternal").claim("workspaceId", consumer)
                .claim("executorPurpose", "remote-state-read").claim("organizationId", org.getId().toString()).build());
        assertNotNull(service.getOrgEntitlementSet("sample", reader));
        assertNull(service.getOrgEntitlementSet("other", reader));
        assertThrows(AccessDeniedException.class, () -> service.getWorkspace("sample", "producer", Map.of(), reader));
        producer.setSharedIds(consumer);
        var result = service.getWorkspace("sample", "producer", Map.of(), reader);
        assertEquals(producer.getId().toString(), result.getData().getId());
        String id = producer.getId().toString();
        when(storageTypeService.getCurrentTerraformState(org.getId().toString(), id))
                .thenReturn("{\"version\":4,\"terraform_version\":\"1.6.0\",\"serial\":7}".getBytes(StandardCharsets.UTF_8));
        var state = service.getCurrentWorkspaceState(id, reader);
        assertTrue(state.getData().getAttributes().get("hosted-state-download-url").toString()
                .endsWith("/workspace/" + id + "/state/terraform.tfstate"));
        producer.setSharedIds(null);
        assertThrows(AccessDeniedException.class, () -> service.getCurrentWorkspaceState(id, reader));
        producer.setSharedIds(consumer);
        producer.setOrganization(organization("other"));
        assertThrows(AccessDeniedException.class, () -> service.authorizeStateRead(producer, reader));
    }
}
