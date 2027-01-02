package io.terrakube.api.plugin.vcs;

import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;
import io.terrakube.api.plugin.execution.JobBranchPolicyException;
import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.PrApplyRequirement;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.webhook.WebhookEventPathType;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

import java.util.UUID;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

@ExtendWith(MockitoExtension.class)
public class WebhookServiceTest {

    WebhookRepository webhookRepository;
    WebhookEventRepository webhookEventRepository;
    GitHubWebhookService gitHubWebhookService;
    GitLabWebhookService gitLabWebhookService;
    BitBucketWebhookService bitBucketWebhookService;
    AzDevOpsWebhookService azDevOpsWebhookService;
    JobRepository jobRepository;
    io.terrakube.api.plugin.execution.JobCreationWriter jobCreationWriter;
    ScheduleJobService scheduleJobService;
    ObjectMapper objectMapper;
    WorkspaceRepository workspaceRepository;
    PrCommentService prCommentService;
    WorkspaceBranchPolicy workspaceBranchPolicy;
    WebhookProperties webhookProperties;
    ModuleRefreshTransactions moduleRefreshTransactions;
    PrApplyAuthorizationService prApplyAuthorizationService;

    WebhookService subject;

    Workspace workspace;
    Webhook webhook;
    WebhookEvent pullRequestEvent;

    @BeforeEach
    public void setup() {
        webhookRepository = mock(WebhookRepository.class);
        webhookEventRepository = mock(WebhookEventRepository.class);
        gitHubWebhookService = mock(GitHubWebhookService.class);
        gitLabWebhookService = mock(GitLabWebhookService.class);
        bitBucketWebhookService = mock(BitBucketWebhookService.class);
        azDevOpsWebhookService = mock(AzDevOpsWebhookService.class);
        jobRepository = mock(JobRepository.class);
        jobCreationWriter = mock(io.terrakube.api.plugin.execution.JobCreationWriter.class);
        org.mockito.Mockito.lenient().doAnswer(inv -> jobRepository.save(inv.getArgument(0))).when(jobCreationWriter).create(any());
        org.mockito.Mockito.lenient().doAnswer(inv -> jobRepository.save(inv.getArgument(0)))
                .when(jobCreationWriter).createPrApply(any(), any());
        scheduleJobService = mock(ScheduleJobService.class);
        objectMapper = new ObjectMapper();
        workspaceRepository = mock(WorkspaceRepository.class);
        prCommentService = mock(PrCommentService.class);
        workspaceBranchPolicy = mock(WorkspaceBranchPolicy.class);
        webhookProperties = new WebhookProperties();
        moduleRefreshTransactions = mock(ModuleRefreshTransactions.class);
        // A mock answers Optional.empty(): every comment author may apply unless a test says otherwise.
        prApplyAuthorizationService = mock(PrApplyAuthorizationService.class);

        subject = new WebhookService(
                webhookRepository,
                webhookEventRepository,
                gitHubWebhookService,
                gitLabWebhookService,
                bitBucketWebhookService,
                azDevOpsWebhookService,
                jobRepository,
                jobCreationWriter,
                scheduleJobService,
                objectMapper,
                workspaceRepository,
                prCommentService,
                workspaceBranchPolicy,
                webhookProperties,
                moduleRefreshTransactions,
                prApplyAuthorizationService);

        workspace = new Workspace();
        workspace.setName("test-workspace");
        workspace.setDefaultTemplate("default-template-id");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        webhook = new Webhook();
        webhook.setWorkspace(workspace);

        pullRequestEvent = new WebhookEvent();
        pullRequestEvent.setEvent(WebhookEventType.PULL_REQUEST);
        pullRequestEvent.setBranch(".*");
        pullRequestEvent.setPath("*");
        pullRequestEvent.setPathType(WebhookEventPathType.PATTERN);
        pullRequestEvent.setTemplateId("pr-template-id");

        // lenient: tests that exercise a non-PR event never consult this row.
        lenient().doReturn(List.of(pullRequestEvent))
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PULL_REQUEST);
    }

    static Stream<Arguments> pushTitles() {
        String prefix = "a".repeat(511);
        return Stream.of(
                Arguments.of("Fix subnet routing\r\n\r\nDetails", "Fix subnet routing"),
                Arguments.of(null, null),
                Arguments.of(" \t \nDetails", null),
                Arguments.of(prefix + "🚀", prefix),
                Arguments.of("é".repeat(300), "é".repeat(256)),
                Arguments.of("a".repeat(600), "a".repeat(512)));
    }

    @ParameterizedTest
    @MethodSource("pushTitles")
    void pushStoresHeadCommitTitle(String message, String expected) throws Exception {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);
        WebhookEvent event = new WebhookEvent();
        event.setEvent(WebhookEventType.PUSH);
        event.setBranch("main");
        event.setPath("*");
        event.setPathType(WebhookEventPathType.PATTERN);
        event.setTemplateId("plan-template");
        doReturn(List.of(event)).when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);
        var head = objectMapper.createObjectNode().put("id", "abc123");
        if (message != null) {
            head.put("message", message);
        }
        String payload = objectMapper.writeValueAsString(Map.of("ref", "refs/heads/main", "head_commit", head,
                "commits", List.of(Map.of("added", List.of("main.tf"), "modified", List.of(), "removed", List.of()))));
        Map<String, String> headers = Map.of("x-github-event", "push");
        GitHubWebhookService parser = new GitHubWebhookService(objectMapper, null, webhookProperties);
        doReturn(parser.parseGitHubPayload(payload, headers)).when(gitHubWebhookService)
                .processWebhook(eq(payload), eq(headers), any(), any(), any());
        org.mockito.Mockito.when(jobRepository.save(any(Job.class))).thenAnswer(inv -> inv.getArgument(0));

        subject.processWebhook(webhookId.toString(), payload, headers);

        ArgumentCaptor<Job> saved = ArgumentCaptor.forClass(Job.class);
        verify(jobRepository).save(saved.capture());
        assertEquals(expected, saved.getValue().getComments());
    }

    private WebhookResult createCommentResult(String command, int prNumber) {
        WebhookResult result = new WebhookResult();
        result.setPrComment(true);
        result.setCommentCommand(command);
        result.setPrNumber(prNumber);
        result.setBranch("main");
        result.setFileChanges(List.of("main.tf"));
        result.setCreatedBy("octocat");
        return result;
    }

    @Test
    public void planCommentAcknowledgesReceiptWhenCommentIdPresent() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        result.setCommentId("998877");

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(prCommentService, times(1)).acknowledgeReceipt(workspace, "998877", 5);
    }

    @Test
    public void planCommentIgnoredWhenPrWorkflowDisabled() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(false);
        WebhookResult result = createCommentResult("plan", 5);

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    public void planCommentCreatesJobWhenPrWorkflowEnabled() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(jobRepository, times(2)).save(any());
        verify(scheduleJobService, times(1)).createJobContextAfterCommit(any());
        verify(prCommentService, never()).postApplyDisabledNotice(any(), any());
    }

    @Test
    public void planCommentThreadsPrApplyEnabledOntoJob() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertTrue(savedJob.isPrApplyEnabled());
    }

    @Test
    public void applyCommentRejectedWhenPrApplyDisabled() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(false);
        WebhookResult result = createCommentResult("apply", 7);

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(jobRepository, never()).save(any());
        verify(workspaceRepository, never()).save(any());
        verify(prCommentService, times(1)).postApplyDisabledNotice(workspace, 7);
    }

    @Test
    public void applyCommentRejectedWhenPrWorkflowDisabledEvenIfApplyEnabled() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(false);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 7);

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(jobRepository, never()).save(any());
        verify(prCommentService, times(1)).postApplyDisabledNotice(workspace, 7);
    }

    @Test
    public void applyCommentLocksWorkspaceAndCreatesJobWhenEnabled() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 7);

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        var lockOrder = inOrder(jobCreationWriter, scheduleJobService);
        ArgumentCaptor<Job> job = ArgumentCaptor.forClass(Job.class);
        lockOrder.verify(jobCreationWriter).createPrApply(job.capture(), eq(WebhookService.buildPrApplyLockDescription(7)));
        assertTrue(job.getValue().isAutoApply());
        assertEquals(7, job.getValue().getPrNumber());
        lockOrder.verify(scheduleJobService).createJobContextAfterCommit(any());
        verify(scheduleJobService, times(1)).createJobContextAfterCommit(any());
        verify(prCommentService, never()).postApplyDisabledNotice(any(), any());
    }

    @Test
    public void applyCommentDoesNotScheduleWhenAtomicCreationFails() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 7);
        org.mockito.Mockito.doThrow(new IllegalStateException("lock write failed"))
                .when(jobCreationWriter).createPrApply(any(), any());

        assertThrows(IllegalStateException.class, () -> subject.handlePrCommentCommand(result, webhook, workspace));
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    public void applyCommentIsRefusedBeforeTheWorkspaceIsLockedWhenTheAuthorMayNotApply() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 7);
        result.setCommentId("comment-7");
        doReturn(Optional.of("`reader` cannot apply")).when(prApplyAuthorizationService)
                .refusalReason(workspace, result, PrApplyRequirement.WRITE);

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertFalse(workspace.isLocked());
        verify(workspaceRepository, never()).save(any());
        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
        verify(prCommentService).postApplyNotAuthorizedNotice(workspace, 7, "`reader` cannot apply");
        verify(prCommentService).acknowledgeRefusal(workspace, "comment-7", 7);
    }

    @Test
    public void applyCommentIsCheckedAgainstTheTriggersApplyRequirement() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        pullRequestEvent.setPrApplyRequirement(PrApplyRequirement.APPROVED);
        WebhookResult result = createCommentResult("apply", 8);
        result.setCommentId("comment-8");
        doReturn(Optional.of("not approved")).when(prApplyAuthorizationService)
                .refusalReason(workspace, result, PrApplyRequirement.APPROVED);

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertFalse(workspace.isLocked());
        verify(scheduleJobService, never()).createJobContext(any());
        verify(prCommentService).postApplyNotAuthorizedNotice(workspace, 8, "not approved");
    }

    @Test
    public void applyCommentIsCheckedAgainstTheStrictestApplyTriggerOfTheWorkspace() throws Exception {
        // The comment matches pullRequestEvent (WRITE), but another trigger that allows apply requires approval:
        // which trigger matches depends on the pull request's branch and files, so it must not lower the bar.
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookEvent stricter = new WebhookEvent();
        stricter.setEvent(WebhookEventType.PULL_REQUEST);
        stricter.setBranch("release/.*");
        stricter.setPath("*");
        stricter.setPathType(WebhookEventPathType.PATTERN);
        stricter.setTemplateId("release-template-id");
        stricter.setPrWorkflowEnabled(true);
        stricter.setPrApplyEnabled(true);
        stricter.setPrApplyRequirement(PrApplyRequirement.APPROVED);
        WebhookEvent approvedWithoutApply = new WebhookEvent();
        approvedWithoutApply.setEvent(WebhookEventType.PULL_REQUEST);
        approvedWithoutApply.setPrApplyRequirement(PrApplyRequirement.APPROVED);
        doReturn(List.of(pullRequestEvent, stricter, approvedWithoutApply))
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PULL_REQUEST);
        WebhookResult result = createCommentResult("apply", 9);
        result.setCommentId("comment-9");
        doReturn(Optional.of("not approved")).when(prApplyAuthorizationService)
                .refusalReason(workspace, result, PrApplyRequirement.APPROVED);

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(prCommentService).postApplyNotAuthorizedNotice(workspace, 9, "not approved");
        verify(scheduleJobService, never()).createJobContext(any());
    }

    @Test
    public void applyRequirementOfATriggerWithoutApplyDoesNotCount() {
        WebhookEvent approvedWithoutApply = new WebhookEvent();
        approvedWithoutApply.setEvent(WebhookEventType.PULL_REQUEST);
        approvedWithoutApply.setPrApplyRequirement(PrApplyRequirement.APPROVED);
        // Apply on but the PR workflow off: an apply comment could not match it either.
        WebhookEvent approvedWithoutWorkflow = new WebhookEvent();
        approvedWithoutWorkflow.setEvent(WebhookEventType.PULL_REQUEST);
        approvedWithoutWorkflow.setPrApplyEnabled(true);
        approvedWithoutWorkflow.setPrApplyRequirement(PrApplyRequirement.APPROVED);
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        doReturn(List.of(pullRequestEvent, approvedWithoutApply, approvedWithoutWorkflow))
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PULL_REQUEST);

        assertEquals(PrApplyRequirement.WRITE,
                WebhookEventMatcher.strictestPrApplyRequirement(webhook, webhookEventRepository));
    }

    @Test
    public void planCommentDoesNotCheckWhetherTheAuthorMayApply() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        verify(prApplyAuthorizationService, never()).refusalReason(any(), any(), any());
        verify(scheduleJobService).createJobContextAfterCommit(any());
    }

    @Test
    public void planCommentThreadsCommandCommentIdOntoJob() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        result.setCommentId("998877");

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertEquals("998877", savedJob.getCommandCommentId());
    }

    @Test
    public void applyCommentThreadsCommandCommentIdOntoJob() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 7);
        result.setCommentId("112233");

        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        subject.handlePrCommentCommand(result, webhook, workspace);

        ArgumentCaptor<Job> job = ArgumentCaptor.forClass(Job.class);
        verify(jobCreationWriter).createPrApply(job.capture(), eq(WebhookService.buildPrApplyLockDescription(7)));
        assertEquals("112233", job.getValue().getCommandCommentId());
    }

    @Test
    public void pushEventWithNoConfiguredTemplateIsNotAnError() throws Exception {
        // A provider delivers every event its hook is subscribed to. When only PULL_REQUEST
        // is configured in Terrakube, an incoming push has no template to match and used to
        // surface as "Error creating the job" in the logs, which made a working setup look
        // broken (issue #3159). It should be ignored quietly and create no job.
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult pushResult = new WebhookResult();
        pushResult.setValid(true);
        pushResult.setEvent("push");
        pushResult.setBranch("main");
        pushResult.setFileChanges(List.of("main.tf"));
        doReturn(pushResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        // No PUSH rows are configured, only the PULL_REQUEST row from setup().
        doReturn(List.of())
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    public void planCommentSetsViaOntoJob() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        result.setVia(JobVia.GITHUB.getValue());

        org.mockito.ArgumentCaptor<Job> captor = org.mockito.ArgumentCaptor.forClass(Job.class);
        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(captor.capture());

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertEquals(JobVia.GITHUB.getValue(), captor.getAllValues().get(0).getVia());
    }

    @Test
    public void jobCreationFallsBackToUiWhenViaIsNull() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        result.setVia(null);

        org.mockito.ArgumentCaptor<Job> captor = org.mockito.ArgumentCaptor.forClass(Job.class);
        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(captor.capture());

        subject.handlePrCommentCommand(result, webhook, workspace);

        assertEquals(JobVia.UI.getValue(), captor.getAllValues().get(0).getVia());
    }

    @Test
    public void applyCommentIsRefusedBeforeTheWorkspaceIsLockedWhenItRestrictsApply() {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        WebhookResult result = createCommentResult("apply", 5);
        doReturn(Optional.of("restricted to main")).when(workspaceBranchPolicy)
                .vcsViolation(workspace, WorkspaceBranchPolicy.Source.PULL_REQUEST, "main", "default-template-id");

        assertThrows(JobBranchPolicyException.class, () -> subject.handlePrCommentCommand(result, webhook, workspace));

        assertFalse(workspace.isLocked());
        verify(workspaceRepository, never()).save(any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    public void planCommentOnAWorkspaceThatRestrictsApplyAsksThePolicyAboutAPullRequest() {
        pullRequestEvent.setPrWorkflowEnabled(true);
        WebhookResult result = createCommentResult("plan", 5);
        doReturn(Optional.of("restricted to main")).when(workspaceBranchPolicy)
                .vcsViolation(workspace, WorkspaceBranchPolicy.Source.PULL_REQUEST, "main", "pr-template-id");

        assertThrows(JobBranchPolicyException.class, () -> subject.handlePrCommentCommand(result, webhook, workspace));

        verify(jobRepository, never()).save(any());
    }

    @Test
    public void refusedCommentCommandPostsANoticeOnThePullRequest() throws Exception {
        pullRequestEvent.setPrWorkflowEnabled(true);
        pullRequestEvent.setPrApplyEnabled(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);
        WebhookResult result = createCommentResult("apply", 5);
        result.setValid(true);
        result.setEvent("issue_comment");
        doReturn(result).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());
        doReturn(Optional.of("restricted to main")).when(workspaceBranchPolicy)
                .vcsViolation(eq(workspace), eq(WorkspaceBranchPolicy.Source.PULL_REQUEST), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(prCommentService).postBranchPolicyNotice(workspace, 5, "restricted to main");
        verify(jobRepository, never()).save(any());
        assertFalse(workspace.isLocked());
    }

    @Test
    public void pushToAnotherBranchStartsNoRunWhenTheWorkspaceRestrictsApply() throws Exception {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);
        WebhookResult pushResult = new WebhookResult();
        pushResult.setValid(true);
        pushResult.setEvent("push");
        pushResult.setBranch("feature/x");
        pushResult.setFileChanges(List.of("main.tf"));
        doReturn(pushResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());
        WebhookEvent pushEvent = new WebhookEvent();
        pushEvent.setEvent(WebhookEventType.PUSH);
        pushEvent.setBranch(".*");
        pushEvent.setPath("*");
        pushEvent.setPathType(WebhookEventPathType.PATTERN);
        pushEvent.setTemplateId("apply-template-id");
        doReturn(List.of(pushEvent)).when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);
        doReturn(Optional.of("restricted to main")).when(workspaceBranchPolicy)
                .vcsViolation(workspace, WorkspaceBranchPolicy.Source.PUSH, "feature/x", "apply-template-id");

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
        verify(prCommentService, never()).postBranchPolicyNotice(any(), any(), any());
    }

    @Test
    public void polledPushToAnotherBranchStartsNoRunWhenTheWorkspaceRestrictsApply() {
        UUID webhookId = UUID.randomUUID();
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);
        WebhookResult pushResult = new WebhookResult();
        pushResult.setBranch("feature/x");
        pushResult.setCommit("abc123");
        WebhookEvent pushEvent = new WebhookEvent();
        pushEvent.setEvent(WebhookEventType.PUSH);
        pushEvent.setBranch(".*");
        pushEvent.setTemplateId("apply-template-id");
        doReturn(List.of(pushEvent)).when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);
        doReturn(Optional.of("restricted to main")).when(workspaceBranchPolicy)
                .vcsViolation(workspace, WorkspaceBranchPolicy.Source.PUSH, "feature/x", "apply-template-id");

        assertFalse(subject.triggerPolledPush(webhookId, pushResult));

        verify(jobRepository, never()).save(any());
    }

    @Test
    public void processWebhookSkipsPullRequestWhenTargetBranchDoesNotMatchWorkspaceBranch() throws Exception {
        webhookProperties.setPrBaseBranchFilter(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult prResult = new WebhookResult();
        prResult.setValid(true);
        prResult.setEvent("pull_request");
        prResult.setBranch("feature/login");
        prResult.setBaseBranch("develop");
        prResult.setFileChanges(List.of("main.tf"));
        doReturn(prResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    public void processWebhookSkipsPullRequestWhenBaseBranchIsMissingWithFilterEnabled() throws Exception {
        webhookProperties.setPrBaseBranchFilter(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult prResult = new WebhookResult();
        prResult.setValid(true);
        prResult.setEvent("pull_request");
        prResult.setBranch("main"); // attacker-controlled source branch
        prResult.setBaseBranch(null);
        prResult.setFileChanges(List.of("main.tf"));
        doReturn(prResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, never()).save(any());
        verify(scheduleJobService, never()).createJobContextAfterCommit(any());
    }

    @Test
    public void processWebhookRunsPullRequestWhenTargetBranchMatchesWorkspaceBranch() throws Exception {
        webhookProperties.setPrBaseBranchFilter(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("develop");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult prResult = new WebhookResult();
        prResult.setValid(true);
        prResult.setEvent("pull_request");
        prResult.setBranch("feature/login");
        prResult.setBaseBranch("develop");
        prResult.setCommit("sha-login");
        prResult.setPrNumber(12);
        prResult.setFileChanges(List.of("main.tf"));
        doReturn(prResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        pullRequestEvent.setBranch("feature/.*");
        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, times(1)).save(any());
        verify(scheduleJobService, times(1)).createJobContextAfterCommit(any());
    }

    @Test
    public void processWebhookAllowsPullRequestWhenTargetBranchFilterIsDisabled() throws Exception {
        webhookProperties.setPrBaseBranchFilter(false);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult prResult = new WebhookResult();
        prResult.setValid(true);
        prResult.setEvent("pull_request");
        prResult.setBranch("feature/login");
        prResult.setBaseBranch("develop");
        prResult.setCommit("sha-login");
        prResult.setPrNumber(12);
        prResult.setFileChanges(List.of("main.tf"));
        doReturn(prResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        pullRequestEvent.setBranch("feature/.*");
        Job savedJob = new Job();
        savedJob.setWorkspace(workspace);
        doReturn(savedJob).when(jobRepository).save(any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(jobRepository, times(1)).save(any());
    }

    @Test
    public void processWebhookQuietlySkipsWhenPrCommentMismatchesTargetBranch() throws Exception {
        webhookProperties.setPrBaseBranchFilter(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult commentResult = createCommentResult("plan", 7);
        commentResult.setValid(true);
        commentResult.setEvent("issue_comment");
        commentResult.setBaseBranch("develop");
        doReturn(commentResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        // Quiet skip: no branch policy warning posted and no job scheduled
        verify(prCommentService, never()).postBranchPolicyNotice(any(), any(), any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    public void processWebhookDoesNotPostNoticeWhenPrNumberIsZeroOrMissing() throws Exception {
        webhookProperties.setPrBaseBranchFilter(true);
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult commentResult = createCommentResult("plan", 0);
        commentResult.setValid(true);
        commentResult.setEvent("issue_comment");
        commentResult.setBaseBranch("develop");
        doReturn(commentResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(prCommentService, never()).postBranchPolicyNotice(any(), any(), any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    public void tagPushMarksModulesDueAndStillReachesTheWorkspace() throws Exception {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setSource("https://github.com/owner/modules.git");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult pushResult = new WebhookResult();
        pushResult.setValid(true);
        pushResult.setEvent("push");
        pushResult.setBranch("v1.2.3");
        pushResult.setTag("v1.2.3");
        pushResult.setFileChanges(List.of("main.tf"));
        doReturn(pushResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());
        doReturn(List.of())
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(moduleRefreshTransactions).markDueBySource("https://github.com/owner/modules", "v1.2.3");
        // The push is still matched against the workspace's push events, as before.
        verify(webhookEventRepository).findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);
    }

    @Test
    public void tagCreateOnlyRefreshesModules() throws Exception {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.setSource("https://github.com/owner/modules");
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult createResult = new WebhookResult();
        createResult.setValid(true);
        createResult.setEvent("create");
        createResult.setTag("v2.0.0");
        doReturn(createResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(moduleRefreshTransactions).markDueBySource("https://github.com/owner/modules", "v2.0.0");
        verify(webhookEventRepository, never()).findByWebhookAndEventOrderByPriorityAsc(any(), any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    public void branchPushDoesNotTouchModules() throws Exception {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        WebhookResult pushResult = new WebhookResult();
        pushResult.setValid(true);
        pushResult.setEvent("push");
        pushResult.setBranch("main");
        pushResult.setFileChanges(List.of("main.tf"));
        doReturn(pushResult).when(gitHubWebhookService).processWebhook(any(), any(), any(), any(), any());
        doReturn(List.of())
                .when(webhookEventRepository)
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH);

        assertDoesNotThrow(() -> subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(moduleRefreshTransactions, never()).markDueBySource(any(), any());
    }

    @Test
    public void processWebhookIgnoresMigratedV2WebhookForSharedProvider() {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        webhook.setMigratedV2(true);
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        assertEquals("", subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(gitHubWebhookService, never()).processWebhook(any(), any(), any(), any(), any());
        verify(bitBucketWebhookService, never()).processWebhook(any(), any(), any());
    }

    @Test
    public void processWebhookIgnoresMigratedV2WebhookForBitbucket() {
        UUID webhookId = UUID.randomUUID();
        workspace.setId(UUID.randomUUID());
        workspace.getVcs().setVcsType(VcsType.BITBUCKET);
        webhook.setMigratedV2(true);
        doReturn(Optional.of(webhook)).when(webhookRepository).findById(webhookId);

        assertEquals("", subject.processWebhook(webhookId.toString(), "{}", Map.of()));

        verify(bitBucketWebhookService, never()).processWebhook(any(), any(), any());
    }
}
