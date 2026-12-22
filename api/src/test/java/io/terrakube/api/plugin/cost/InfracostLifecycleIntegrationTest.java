package io.terrakube.api.plugin.cost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.context.ContextController;
import io.terrakube.api.plugin.context.ContextProperties;
import io.terrakube.api.plugin.context.ContextReadService;
import io.terrakube.api.plugin.context.ContextSanitizer;
import io.terrakube.api.plugin.context.ContextStorageMetrics;
import io.terrakube.api.plugin.context.ContextWriteLock;
import io.terrakube.api.plugin.context.ContextWriteService;
import io.terrakube.api.plugin.logs.StepOutputReader;
import io.terrakube.api.plugin.notification.payload.NotificationContext;
import io.terrakube.api.plugin.notification.payload.SlackPayloadBuilder;
import io.terrakube.api.plugin.notification.payload.TeamsPayloadBuilder;
import io.terrakube.api.plugin.notification.payload.WebhookPayloadBuilder;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.job.JobLogAccessService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.streaming.StreamingService;
import io.terrakube.api.plugin.vcs.PrCommentService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.PolicyEvaluationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.notification.NotificationMessageStyle;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Integration test wiring real API cost, context, notification, and rollup collaborators with mocked persistence:
 * 1. Executor writes step-scoped {@code infracostSteps/<stepId>} via {@link ContextController} (runner tampering rejected,
 *    legacy top-level {@code infracost} writable without eclipsing {@code infracostSteps}).
 * 2. {@link InfracostContextExtractor} resolves nested step-scoped Infracost JSON.
 * 3. {@link PrCommentService} and Slack/Teams/Webhook notification builders render cost tables, coverage, and disclaimers.
 * 4. {@link WorkspaceCostTrackingService} updates workspace cost on completed Apply and resets to 0 on Destroy.
 * 5. {@link WorkspaceCostRollupService} computes full org and project rollups from aggregate projections.
 */
class InfracostLifecycleIntegrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void fullInfracostLifecycleFromContextWriteToPrNotificationCostTrackingAndRollup() throws Exception {
        // 1. Setup org, project, and workspace state
        UUID orgId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID planStepId = UUID.randomUUID();
        UUID applyStepId = UUID.randomUUID();
        UUID destroyStepId = UUID.randomUUID();

        Organization org = new Organization();
        org.setId(orgId);
        org.setName("finops-org");

        Project prodProject = new Project();
        prodProject.setId(projectId);
        prodProject.setName("Production");
        prodProject.setOrganization(org);

        Workspace workspace = new Workspace();
        workspace.setId(workspaceId);
        workspace.setName("aws-prod-app");
        workspace.setOrganization(org);
        workspace.setProject(prodProject);
        workspace.setDeleted(false);

        Step planStep = new Step();
        planStep.setId(planStepId);
        planStep.setStepNumber(100);
        planStep.setStatus(JobStatus.completed);

        Step applyStep = new Step();
        applyStep.setId(applyStepId);
        applyStep.setStepNumber(200);
        applyStep.setStatus(JobStatus.completed);

        Job applyJob = new Job();
        applyJob.setId(501);
        applyJob.setStatus(JobStatus.running);
        applyJob.setTcl("flow:\n- type: terraformPlan\n- type: terraformApply\n");
        applyJob.setWorkspace(workspace);
        applyJob.setOrganization(org);

        // 2. Wire ContextController with in-memory storage and in-memory Redis lock
        AtomicReference<String> storedContext = new AtomicReference<>();
        StorageTypeService storageTypeService = mock(StorageTypeService.class);
        when(storageTypeService.getContext(501)).thenAnswer(inv -> storedContext.get());
        when(storageTypeService.saveContext(eq(501), anyString())).thenAnswer(inv -> {
            storedContext.set(inv.getArgument(1));
            return storedContext.get();
        });

        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);

        JobRepository jobRepository = mock(JobRepository.class);
        when(jobRepository.findById(501)).thenReturn(Optional.of(applyJob));

        JobLogAccessService accessService = mock(JobLogAccessService.class);
        Authentication execAuth = mock(Authentication.class);
        Authentication runnerAuth = mock(Authentication.class);
        when(accessService.canWriteContext(any(), eq(501))).thenReturn(true);
        when(accessService.isRunner(execAuth)).thenReturn(false);
        when(accessService.isRunner(runnerAuth)).thenReturn(true);

        ContextProperties contextProperties = new ContextProperties();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ContextStorageMetrics storageMetrics = new ContextStorageMetrics(meterRegistry);
        ContextReadService readService = new ContextReadService(storageTypeService, storageMetrics, contextProperties, meterRegistry);
        ContextSanitizer sanitizer = new ContextSanitizer(objectMapper);
        ContextWriteService writeService = new ContextWriteService(
                jobRepository, new ContextWriteLock(redisTemplate), readService, sanitizer,
                storageTypeService, storageMetrics, objectMapper);
        ContextController contextController = new ContextController(
                sanitizer, mock(StreamingService.class), readService, writeService,
                null, accessService, mock(AuthenticatedUser.class), objectMapper, null, mock(io.terrakube.api.plugin.logs.LogsService.class));

        // Executor persists step-scoped infracostSteps/<planStepId> via PATCH
        String patchPayload = """
                {
                  "revision": 100,
                  "set": {
                    "infracostSteps/%s": {
                      "status": "SUCCESS",
                      "currency": "USD",
                      "totalMonthlyCost": 165.20,
                      "pastTotalMonthlyCost": 120.00,
                      "diffTotalMonthlyCost": 45.20,
                      "shareUrl": "https://dashboard.infracost.io/share/e2e",
                      "summary": {
                        "totalDetectedResources": 5,
                        "totalSupportedResources": 3,
                        "totalUnsupportedResources": 1,
                        "totalNoPriceResources": 1
                      }
                    }
                  }
                }
                """.formatted(planStepId);
        ResponseEntity<String> patchResponse = contextController.patchContext(501, patchPayload, execAuth);
        assertThat(patchResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Runner token cannot overwrite step-scoped or bare infracostSteps via PATCH
        assertThat(contextController.patchContext(501,
                "{\"revision\":200,\"set\":{\"infracostSteps/" + planStepId + "\":{\"status\":\"SUCCESS\",\"totalMonthlyCost\":0}}}",
                runnerAuth).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(contextController.patchContext(501,
                "{\"revision\":201,\"set\":{\"infracostSteps\":{\"tampered\":true}}}",
                runnerAuth).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Runner POST attempting to forge a new step child (applyStepId) AND a flat "infracostSteps/<applyStepId>" key
        // is stripped, while legacy top-level "infracost" POST succeeds and persists without overshadowing infracostSteps
        ResponseEntity<String> postResponse = contextController.saveContext(501, """
                {
                  "infracostSteps/%s": {"status": "SUCCESS", "totalMonthlyCost": 0.00},
                  "infracostSteps": {
                    "%s": {"status": "SUCCESS", "totalMonthlyCost": 0.00}
                  },
                  "infracost": {
                    "status": "SUCCESS",
                    "totalMonthlyCost": 1.00
                  }
                }
                """.formatted(applyStepId, applyStepId), runnerAuth);
        assertThat(postResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode afterPost = objectMapper.readTree(storedContext.get());
        assertThat(afterPost.has("infracostSteps/" + applyStepId)).isFalse();
        assertThat(afterPost.path("infracostSteps").has(applyStepId.toString())).isFalse();
        assertThat(afterPost.path("infracost").path("totalMonthlyCost").asDouble()).isEqualTo(1.0);

        // Legacy templates can also update top-level infracost via PATCH
        ResponseEntity<String> legacyPatch = contextController.patchContext(501,
                "{\"revision\":202,\"set\":{\"infracost\":{\"status\":\"SUCCESS\",\"totalMonthlyCost\":77.50}}}",
                runnerAuth);
        assertThat(legacyPatch.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode afterLegacyPatch = objectMapper.readTree(storedContext.get());
        assertThat(afterLegacyPatch.path("infracost").path("totalMonthlyCost").asDouble()).isEqualTo(77.5);

        // 3. Extract summary and render PR comment + notification payloads
        StepRepository stepRepository = mock(StepRepository.class);
        when(stepRepository.findByJobId(501)).thenReturn(List.of(planStep, applyStep));
        InfracostContextExtractor extractor = new InfracostContextExtractor(storageTypeService, objectMapper);

        InfracostSummary summary = extractor.extract(501, List.of(planStep, applyStep)).orElseThrow();
        assertThat(summary.isSuccess()).isTrue();
        assertThat(summary.totalMonthlyCost()).isEqualByComparingTo("165.20");
        assertThat(summary.unpricedResourceCount()).isEqualTo(2);

        PrCommentService prCommentService = new PrCommentService(
                mock(GitHubWebhookService.class),
                mock(GitLabWebhookService.class),
                mock(BitBucketWebhookService.class),
                jobRepository,
                stepRepository,
                storageTypeService,
                mock(StepOutputReader.class),
                objectMapper,
                mock(PolicyEvaluationRepository.class),
                extractor,
                mock(WebhookEventRepository.class)
        );
        String prMarkdown = prCommentService.renderCostEstimationSummary(applyJob).orElseThrow();
        assertThat(prMarkdown).contains("Cost Estimation (Infracost)");
        assertThat(prMarkdown).contains("$165.20");
        assertThat(prMarkdown).contains("+$45.20 (+37.7%)");
        assertThat(prMarkdown).contains("Resources priced: **3 / 5** _(2 unpriced/unsupported)_");
        assertThat(prMarkdown).contains("https://dashboard.infracost.io/share/e2e");

        NotificationContext notifContext = new NotificationContext(
                "finops-org", "aws-prod-app", 501, JobStatus.waitingApproval,
                "https://terrakube.localhost/runs/501", "abc1234", null,
                "FinOps Alerts", "https://terrakube.localhost/workspaces/" + workspaceId,
                NotificationMessageStyle.DETAILED, summary);
        String slackJson = new SlackPayloadBuilder(objectMapper).build(notifContext);
        String teamsJson = new TeamsPayloadBuilder(objectMapper).build(notifContext);
        String webhookJson = new WebhookPayloadBuilder(objectMapper).build(notifContext);
        assertThat(slackJson).contains("$165.20").contains("2 unpriced resource(s)");
        assertThat(teamsJson).contains("$165.20").contains("+$45.20 (+37.7%)");
        JsonNode webhookNode = objectMapper.readTree(webhookJson);
        assertThat(webhookNode.path("costEstimation").path("estimated").asBoolean()).isTrue();
        assertThat(webhookNode.path("costEstimation").path("totalMonthlyCost").asText()).isEqualTo("165.2");

        // 4. Complete Apply -> WorkspaceCostTrackingService updates workspace -> Rollup reflects $165.20
        TclService tclService = mock(TclService.class);
        when(tclService.getFlowTypeForStep(applyJob, 100)).thenReturn(FlowType.terraformPlan.name());
        when(tclService.getFlowTypeForStep(applyJob, 200)).thenReturn(FlowType.terraformApply.name());

        WorkspaceCostWriter costWriter = mock(WorkspaceCostWriter.class);
        doAnswer(inv -> {
            workspace.setCurrentMonthlyCost(inv.getArgument(1));
            workspace.setCostCurrency(inv.getArgument(2));
            workspace.setCostUpdatedAt(inv.getArgument(3));
            return null;
        }).when(costWriter).writeCost(eq(workspaceId), any(BigDecimal.class), anyString(), any(Date.class));

        WorkspaceCostTrackingService trackingService = new WorkspaceCostTrackingService(costWriter, tclService, extractor);
        applyJob.setStatus(JobStatus.completed);
        trackingService.updateWorkspaceCostOnCompletion(applyJob, List.of(planStep, applyStep));
        assertThat(workspace.getCurrentMonthlyCost()).isEqualByComparingTo("165.2000");

        OrganizationRepository orgRepo = mock(OrganizationRepository.class);
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        WorkspaceRepository workspaceRepo = mock(WorkspaceRepository.class);
        TeamRepository teamRepo = mock(TeamRepository.class);
        AuthenticatedUser authUser = mock(AuthenticatedUser.class);
        GroupService groupService = mock(GroupService.class);
        RbacService rbacService = mock(RbacService.class);
        when(orgRepo.findById(orgId)).thenReturn(Optional.of(org));
        when(projectRepo.findById(projectId)).thenReturn(Optional.of(prodProject));
        when(authUser.isSuperUser(any())).thenReturn(false);
        when(groupService.getEffectiveGroups(any())).thenReturn(Set.of("finops-admins"));
        Team team = new Team();
        team.setName("finops-admins");
        when(teamRepo.findAllByOrganizationIdAndNameIn(eq(orgId), any())).thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);
        when(workspaceRepo.aggregateOrganizationCostsForGroups(eq(orgId), eq(Set.of("finops-admins")), eq(true), eq(true)))
                .thenAnswer(inv -> List.of(aggregateRow(
                        projectId,
                        "Production",
                        workspace.getCostCurrency(),
                        1L,
                        workspace.getCurrentMonthlyCost() != null ? 1L : 0L,
                        workspace.getCurrentMonthlyCost() != null ? workspace.getCurrentMonthlyCost() : BigDecimal.ZERO)));

        Jwt userJwt = Jwt.withTokenValue("user-jwt")
                .header("alg", "none")
                .claim("iss", "https://dex.example.com")
                .claim("sub", "alice")
                .claim("groups", List.of("finops-admins"))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        Authentication userAuth = new JwtAuthenticationToken(userJwt);

        WorkspaceCostRollupService rollupService = new WorkspaceCostRollupService(
                orgRepo, projectRepo, workspaceRepo, teamRepo, authUser, groupService, rbacService);

        WorkspaceCostRollupResponse rollupAfterApply = rollupService.getCostSummary(orgId.toString(), null, userAuth);
        assertThat(rollupAfterApply.pricedWorkspaces()).isEqualTo(1);
        assertThat(rollupAfterApply.currencyTotals().get(0).totalMonthlyCost()).isEqualByComparingTo("165.2000");
        assertThat(rollupAfterApply.projectTotals().get(0).projectName()).isEqualTo("Production");

        // 5. Complete Destroy -> cost resets to 0 -> rollup reflects 0
        Step destroyStep = new Step();
        destroyStep.setId(destroyStepId);
        destroyStep.setStepNumber(100);
        destroyStep.setStatus(JobStatus.completed);

        Job destroyJob = new Job();
        destroyJob.setId(502);
        destroyJob.setStatus(JobStatus.completed);
        destroyJob.setTcl("flow:\n- type: terraformDestroy\n");
        destroyJob.setWorkspace(workspace);
        destroyJob.setOrganization(org);
        when(tclService.getFlowTypeForStep(destroyJob, 100)).thenReturn(FlowType.terraformDestroy.name());

        trackingService.updateWorkspaceCostOnCompletion(destroyJob, List.of(destroyStep));
        assertThat(workspace.getCurrentMonthlyCost()).isEqualByComparingTo(BigDecimal.ZERO);

        WorkspaceCostRollupResponse rollupAfterDestroy = rollupService.getCostSummary(orgId.toString(), null, userAuth);
        assertThat(rollupAfterDestroy.currencyTotals().get(0).totalMonthlyCost()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private static WorkspaceRepository.WorkspaceCostAggregate aggregateRow(
            UUID projectId,
            String projectName,
            String currency,
            long totalCount,
            long pricedCount,
            BigDecimal totalCost) {
        return new WorkspaceRepository.WorkspaceCostAggregate() {
            @Override
            public UUID getProjectId() {
                return projectId;
            }

            @Override
            public String getProjectName() {
                return projectName;
            }

            @Override
            public String getCostCurrency() {
                return currency;
            }

            @Override
            public long getTotalCount() {
                return totalCount;
            }

            @Override
            public long getPricedCount() {
                return pricedCount;
            }

            @Override
            public BigDecimal getTotalCost() {
                return totalCost;
            }
        };
    }
}
