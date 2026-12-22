package io.terrakube.api.plugin.security.state;

import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.security.federated.FederatedLookupService;
import io.terrakube.api.plugin.security.groups.dex.DexGroupServiceImpl;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.federated.Federated;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StateServiceSecurityTest {

    private StateService stateService;
    private WorkspaceRepository workspaceRepository;
    private io.terrakube.api.repository.TeamRepository teamRepository;
    private io.terrakube.api.plugin.security.rbac.RbacService rbacService;
    private io.terrakube.api.repository.StepRepository stepRepository;
    private TclService tclService;
    private FederatedLookupService federatedLookupService;
    private AuthenticatedUser authenticatedUser;
    private UUID orgId;
    private UUID wsId;

    @BeforeEach
    void setUp() {
        workspaceRepository = mock(WorkspaceRepository.class);
        teamRepository = mock(io.terrakube.api.repository.TeamRepository.class);
        rbacService = mock(io.terrakube.api.plugin.security.rbac.RbacService.class);
        stepRepository = mock(io.terrakube.api.repository.StepRepository.class);
        tclService = mock(TclService.class);

        stateService = new StateService(teamRepository, workspaceRepository, rbacService, stepRepository, tclService);
        federatedLookupService = mock(FederatedLookupService.class);
        ReflectionTestUtils.setField(stateService, "groupService",
                new DexGroupServiceImpl(null, null, null, federatedLookupService));
        authenticatedUser = mock(AuthenticatedUser.class);
        ReflectionTestUtils.setField(stateService, "authenticatedUser", authenticatedUser);
        ReflectionTestUtils.setField(stateService, "instanceOwner", "owner@example.com");

        orgId = UUID.randomUUID();
        wsId = UUID.randomUUID();
    }

    @Test
    void testManageStateOwnWorkspaceReturnsTrue() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString()
        ));

        assertTrue(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateDifferentWorkspaceReturnsFalse() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString()
        ));

        UUID otherWsId = UUID.randomUUID();
        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), otherWsId.toString()));
    }

    @Test
    void testManageStateDifferentOrganizationReturnsFalse() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString()
        ));

        UUID otherOrgId = UUID.randomUUID();
        assertFalse(stateService.hasManageStatePermission(jwt, otherOrgId.toString(), wsId.toString()));
    }

    // GHSA-jh8m-j8wq-fx4j: the executor service token reaches the state of the workspace its job runs in
    @Test
    void testManageStateExecutorServiceOfAJobInTheWorkspaceReturnsTrue() {
        JwtAuthenticationToken jwt = executorServiceTokenOfJob42();

        assertTrue(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateExecutorServiceOfAJobInAnotherWorkspaceReturnsFalse() {
        JwtAuthenticationToken jwt = executorServiceTokenOfJob42();

        String anotherWorkspace = UUID.randomUUID().toString();
        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), anotherWorkspace));
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), anotherWorkspace));
        // The workspace of the job, asked for under another organization
        assertFalse(stateService.hasManageStatePermission(jwt, UUID.randomUUID().toString(), wsId.toString()));
    }

    @Test
    void testManageStateExecutorServiceWithoutAJobReturnsFalse() {
        executorServiceTokenOfJob42();
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)"
        ));

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    // Job 42 runs in the workspace of these tests; the token names it.
    private JwtAuthenticationToken executorServiceTokenOfJob42() {
        io.terrakube.api.rs.Organization organization = new io.terrakube.api.rs.Organization();
        organization.setId(orgId);
        Workspace jobWorkspace = new Workspace();
        jobWorkspace.setId(wsId);
        jobWorkspace.setOrganization(organization);
        io.terrakube.api.rs.job.Job job = new io.terrakube.api.rs.job.Job();
        job.setId(42);
        job.setOrganization(organization);
        job.setWorkspace(jobWorkspace);
        io.terrakube.api.repository.JobRepository jobRepository = mock(io.terrakube.api.repository.JobRepository.class);
        when(jobRepository.findById(42)).thenReturn(Optional.of(job));
        ReflectionTestUtils.setField(stateService, "executorServiceScope",
                new io.terrakube.api.plugin.security.token.ExecutorServiceScope(jobRepository));

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "jobId", "42",
                "organizationId", orgId.toString()
        ));
        return jwt;
    }

    @Test
    void testManageStateUnknownInternalFailsClosed() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (TOKEN)"
        ));

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testReadStateOwnWorkspaceReturnsTrue() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString()
        ));

        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceGlobalSharingSameOrgReturnsTrue() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization org = new Organization();
        org.setId(orgId);

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(org);
        targetWs.setGlobalRemoteState(true);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceGlobalSharingDiffOrgReturnsFalse() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();
        UUID otherOrgId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization targetOrg = new Organization();
        targetOrg.setId(otherOrgId);

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(targetOrg);
        targetWs.setGlobalRemoteState(true);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertFalse(stateService.hasReadStatePermission(jwt, otherOrgId.toString(), targetWsId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceProjectSharingSameProjectReturnsTrue() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization org = new Organization();
        org.setId(orgId);
        Project project = new Project();
        project.setId(projectId);

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(org);
        targetWs.setProject(project);
        targetWs.setGlobalRemoteState(false);
        targetWs.setProjectRemoteState(true);

        Workspace consumerWs = new Workspace();
        consumerWs.setId(consumerWsId);
        consumerWs.setOrganization(org);
        consumerWs.setProject(project);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceProjectSharingDifferentProjectReturnsFalse() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization org = new Organization();
        org.setId(orgId);
        Project targetProject = new Project();
        targetProject.setId(UUID.randomUUID());
        Project consumerProject = new Project();
        consumerProject.setId(UUID.randomUUID());

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(org);
        targetWs.setProject(targetProject);
        targetWs.setGlobalRemoteState(false);
        targetWs.setProjectRemoteState(true);

        Workspace consumerWs = new Workspace();
        consumerWs.setId(consumerWsId);
        consumerWs.setOrganization(org);
        consumerWs.setProject(consumerProject);

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));
        when(workspaceRepository.findById(consumerWsId)).thenReturn(Optional.of(consumerWs));

        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void projectSharingRequiresMatchingProjectsAndOrganizationsButKeepsIndividualGrants() {
        UUID targetId = UUID.randomUUID();
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal", "organizationId", orgId.toString(), "workspaceId", wsId.toString()));
        Organization org = new Organization();
        org.setId(orgId);
        Organization otherOrg = new Organization();
        otherOrg.setId(UUID.randomUUID());
        Project project = new Project();
        project.setId(UUID.randomUUID());
        Workspace target = new Workspace();
        target.setId(targetId);
        target.setOrganization(org);
        target.setProject(project);
        target.setGlobalRemoteState(false);
        target.setProjectRemoteState(true);
        Workspace consumer = new Workspace();
        consumer.setId(wsId);
        consumer.setOrganization(org);
        consumer.setProject(project);
        when(workspaceRepository.findById(targetId)).thenReturn(Optional.of(target));
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(consumer));

        consumer.setOrganization(otherOrg);
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        consumer.setOrganization(org);
        consumer.setProject(null);
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        consumer.setProject(project);
        target.setProject(null);
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        target.setProject(project);
        target.setProjectRemoteState(false);
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        target.setProjectRemoteState(true);
        consumer.setProject(null);
        target.setSharedIds(wsId.toString());
        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), targetId.toString()));
        consumer.setProject(project);
        target.setSharedIds(null);
        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceExplicitSharedIdsReturnsTrue() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization org = new Organization();
        org.setId(orgId);

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(org);
        targetWs.setGlobalRemoteState(false);
        targetWs.setSharedIds(UUID.randomUUID() + "," + consumerWsId + "," + UUID.randomUUID());

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void testReadStateCrossWorkspaceNotSharedReturnsFalse() {
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        Organization org = new Organization();
        org.setId(orgId);

        Workspace targetWs = new Workspace();
        targetWs.setId(targetWsId);
        targetWs.setOrganization(org);
        targetWs.setGlobalRemoteState(false);
        targetWs.setSharedIds(UUID.randomUUID().toString());

        when(workspaceRepository.findById(targetWsId)).thenReturn(Optional.of(targetWs));

        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void testCrossWorkspaceConsumerCannotManageOrRollbackTargetWorkspace() {
        // Even if target workspace shares state globally, consumer token must NEVER have manage/rollback permission
        UUID consumerWsId = wsId;
        UUID targetWsId = UUID.randomUUID();

        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "organizationId", orgId.toString(),
                "workspaceId", consumerWsId.toString()
        ));

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), targetWsId.toString()));
    }

    @Test
    void testManageStateMissingOrgIdReturnsFalse() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "workspaceId", wsId.toString()
        ));

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testReadStateMissingOrgIdReturnsFalse() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "workspaceId", wsId.toString()
        ));

        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateUserTokenWithManageStatePermissionReturnsTrue() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://dex.example.com",
                "groups", java.util.List.of("dev-team")
        ));

        io.terrakube.api.rs.team.Team team = new io.terrakube.api.rs.team.Team();
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, java.util.List.of("dev-team")))
                .thenReturn(java.util.List.of(team));
        when(rbacService.canManageState(team)).thenReturn(true);

        assertTrue(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateUserTokenWithoutManageStatePermissionReturnsFalse() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://dex.example.com",
                "groups", java.util.List.of("dev-team")
        ));

        io.terrakube.api.rs.team.Team team = new io.terrakube.api.rs.team.Team();
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, java.util.List.of("dev-team")))
                .thenReturn(java.util.List.of(team));
        when(rbacService.canManageState(team)).thenReturn(false);
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.empty());

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testHttpBackendAccessAllowedWithValidBasicAuthWorkspaceToken() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);
        UUID stepId = UUID.randomUUID();
        io.terrakube.api.rs.job.step.Step activeStep = new io.terrakube.api.rs.job.step.Step();
        activeStep.setId(stepId);
        activeStep.setStatus(io.terrakube.api.rs.job.JobStatus.running);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(activeStep));

        String token = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), 300);

        StateService.HttpBackendAccessResult basicResult = stateService.authorizeHttpBackendAccess(basicHeader("terraform", token), orgId.toString(), wsId.toString());
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED, basicResult.decision());
        assertEquals("101", basicResult.jobId());
        assertEquals(stepId.toString(), basicResult.stepId());

        StateService.HttpBackendAccessResult bearerResult = stateService.authorizeHttpBackendAccess("Bearer " + token, orgId.toString(), wsId.toString());
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED, bearerResult.decision());
        assertEquals("101", bearerResult.jobId());
        assertEquals(stepId.toString(), bearerResult.stepId());
    }

    @Test
    void testHttpBackendAccessUnauthorizedWhenMissingOrMalformedHeaders() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);

        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess(null, orgId.toString(), wsId.toString()).decision());
        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess("", orgId.toString(), wsId.toString()).decision());
        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess("Basic !!!not-base64!!!", orgId.toString(), wsId.toString()).decision());
        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess(basicHeader("", "some-token"), orgId.toString(), wsId.toString()).decision());
        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", ""), orgId.toString(), wsId.toString()).decision());
    }

    @Test
    void testHttpBackendAccessUnauthorizedWhenTokenExpiredOrStepCompleted() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);
        UUID stepId = UUID.randomUUID();
        io.terrakube.api.rs.job.step.Step completedStep = new io.terrakube.api.rs.job.step.Step();
        completedStep.setId(stepId);
        completedStep.setStatus(io.terrakube.api.rs.job.JobStatus.completed);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(completedStep));

        String activeTokenWithCompletedStep = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), 300);

        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", activeTokenWithCompletedStep), orgId.toString(), wsId.toString()).decision());

        String expiredToken = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), -120);

        assertEquals(StateService.HttpBackendAccessDecision.UNAUTHORIZED,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", expiredToken), orgId.toString(), wsId.toString()).decision());
    }

    @Test
    void testHttpBackendAccessForbiddenForMismatchedScopeOrNonWorkspaceTokens() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);
        ReflectionTestUtils.setField(stateService, "patJwtSecret", TEST_PAT_SECRET);

        UUID stepId = UUID.randomUUID();
        io.terrakube.api.rs.job.step.Step activeStep = new io.terrakube.api.rs.job.step.Step();
        activeStep.setId(stepId);
        activeStep.setStatus(io.terrakube.api.rs.job.JobStatus.running);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(activeStep));

        String wsToken = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), 300);

        // Mismatched workspace
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", wsToken), orgId.toString(), UUID.randomUUID().toString()).decision());
        // Mismatched organization
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", wsToken), UUID.randomUUID().toString(), wsId.toString()).decision());

        // EXECUTOR_SERVICE token (unscoped) must be rejected on HTTP backend
        String executorServiceToken = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (EXECUTOR)", Map.of(), 300);
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", executorServiceToken), orgId.toString(), wsId.toString()).decision());

        // REGISTRY_SERVICE token must be rejected
        String registryServiceToken = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (REGISTRY)", Map.of(), 300);
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", registryServiceToken), orgId.toString(), wsId.toString()).decision());

        // User PAT token must be rejected with FORBIDDEN
        String userPatToken = signToken(TEST_PAT_SECRET, "Terrakube", "user@example.com", Map.of(
                "groups", java.util.List.of("TERRAKUBE_ADMIN")
        ), 300);
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(basicHeader("terraform", userPatToken), orgId.toString(), wsId.toString()).decision());
    }

    private static final String TEST_INTERNAL_SECRET = "dGVycmFrdWJlLWludGVybmFsLXNlY3JldC1rZXktZm9yLXRlc3RpbmctMjU2Yml0cw";
    private static final String TEST_PAT_SECRET = "dGVycmFrdWJlLXBhdC1zZWNyZXQta2V5LWZvci10ZXN0aW5nLTI1NmJpdHMtdG9rZW4";

    private String signToken(String base64UrlSecret, String issuer, String subject, Map<String, Object> extraClaims, long expirySecondsOffset) {
        javax.crypto.SecretKey key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(io.jsonwebtoken.io.Decoders.BASE64URL.decode(base64UrlSecret));
        java.time.Instant now = java.time.Instant.now();
        var builder = io.jsonwebtoken.Jwts.builder()
                .setIssuer(issuer)
                .setSubject(subject)
                .setIssuedAt(java.util.Date.from(now.minusSeconds(10)))
                .setExpiration(java.util.Date.from(now.plusSeconds(expirySecondsOffset)));
        if (extraClaims != null) {
            extraClaims.forEach(builder::claim);
        }
        return builder.signWith(key).compact();
    }

    private String basicHeader(String username, String password) {
        String raw = username + ":" + password;
        return "Basic " + java.util.Base64.getEncoder().encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void testReadStateUserTokenDelegatesToManageState() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://dex.example.com",
                "groups", java.util.List.of("dev-team")
        ));

        io.terrakube.api.rs.team.Team team = new io.terrakube.api.rs.team.Team();
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, java.util.List.of("dev-team")))
                .thenReturn(java.util.List.of(team));
        when(rbacService.canManageState(team)).thenReturn(true);

        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateOwnerEmailReturnsTrue() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://dex.example.com",
                "email", "owner@example.com"
        ));

        assertTrue(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateFederatedTokenWithOwnerEmailIsNotOwner() {
        // The external identity provider decides the email claim
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://token.actions.githubusercontent.com",
                "email", "owner@example.com"
        ));
        when(authenticatedUser.isFederatedAccount(any())).thenReturn(true);
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.empty());

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testManageStateFederatedTokenIgnoresGroupsClaim() {
        // The external identity provider puts a Terrakube team into "groups"; the token acts as its credential only
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "https://token.actions.githubusercontent.com",
                "groups", java.util.List.of("dev-team")
        ));
        Federated federated = new Federated();
        federated.setName("ci-team");
        when(federatedLookupService.findAllAuthorized(any())).thenReturn(java.util.List.of(federated));

        io.terrakube.api.rs.team.Team team = new io.terrakube.api.rs.team.Team();
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, java.util.List.of("dev-team")))
                .thenReturn(java.util.List.of(team));
        when(rbacService.canManageState(team)).thenReturn(true);
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.empty());

        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testHttpBackendStepWriteAuthorizationForDifferentFlowTypes() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);

        UUID stepId = UUID.randomUUID();
        io.terrakube.api.rs.job.Job job = new io.terrakube.api.rs.job.Job();
        job.setId(101);

        io.terrakube.api.rs.job.step.Step activeStep = new io.terrakube.api.rs.job.step.Step();
        activeStep.setId(stepId);
        activeStep.setStepNumber(100);
        activeStep.setStatus(io.terrakube.api.rs.job.JobStatus.running);
        activeStep.setJob(job);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(activeStep));

        String token = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), 300);
        String header = basicHeader("terraform", token);

        // 1. terraformPlan: Read (isWrite=false) -> ALLOWED, Write (isWrite=true) -> FORBIDDEN
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("terraformPlan");
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), false).decision());
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 2. terraformPlanDestroy: Write -> FORBIDDEN
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("terraformPlanDestroy");
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 3. terraformApply: Read -> ALLOWED, Write -> ALLOWED
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("terraformApply");
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), false).decision());
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 4. terraformDestroy: Write -> ALLOWED
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("terraformDestroy");
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 5. customScripts: Write -> ALLOWED
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("customScripts");
        assertEquals(StateService.HttpBackendAccessDecision.ALLOWED,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 6. Unknown or unmatched flow type: fails closed -> FORBIDDEN
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn("someCustomFlow");
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());

        // 7. Null flow type: fails closed -> FORBIDDEN
        when(tclService.getFlowTypeForStep(job, 100)).thenReturn(null);
        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());
    }

    @Test
    void testHttpBackendStepWriteFailsClosedWhenStepOrJobMissing() {
        ReflectionTestUtils.setField(stateService, "internalJwtSecret", TEST_INTERNAL_SECRET);

        UUID stepId = UUID.randomUUID();
        String token = signToken(TEST_INTERNAL_SECRET, "TerrakubeInternal", "TerrakubeInternal (TOKEN)", Map.of(
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "101",
                "stepId", stepId.toString()
        ), 300);
        String header = basicHeader("terraform", token);

        // Step has null job -> write fails closed
        io.terrakube.api.rs.job.step.Step stepWithoutJob = new io.terrakube.api.rs.job.step.Step();
        stepWithoutJob.setId(stepId);
        stepWithoutJob.setStatus(io.terrakube.api.rs.job.JobStatus.running);
        stepWithoutJob.setJob(null);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(stepWithoutJob));

        assertEquals(StateService.HttpBackendAccessDecision.FORBIDDEN,
                stateService.authorizeHttpBackendAccess(header, orgId.toString(), wsId.toString(), true).decision());
    }

    @Test
    void remoteReaderCannotManageEvenOwnStateAndMustHaveSharingForDownloads() {
        JwtAuthenticationToken jwt = mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "TerrakubeInternal",
                "organizationId", orgId.toString(), "workspaceId", wsId.toString(),
                "executorPurpose", "remote-state-read"));
        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), wsId.toString()));
        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), wsId.toString()));
        UUID targetId = UUID.randomUUID();
        Workspace target = new Workspace();
        target.setGlobalRemoteState(false);
        Organization org = new Organization();
        org.setId(orgId);
        target.setOrganization(org);
        when(workspaceRepository.findById(targetId)).thenReturn(Optional.of(target));
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        target.setSharedIds(wsId.toString());
        assertTrue(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
        assertFalse(stateService.hasManageStatePermission(jwt, orgId.toString(), targetId.toString()));
        org.setId(UUID.randomUUID());
        assertFalse(stateService.hasReadStatePermission(jwt, orgId.toString(), targetId.toString()));
    }
}
