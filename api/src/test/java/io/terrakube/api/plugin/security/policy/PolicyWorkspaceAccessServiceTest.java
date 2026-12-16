package io.terrakube.api.plugin.security.policy;

import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class PolicyWorkspaceAccessServiceTest {

    private TeamRepository teamRepository;
    private WorkspaceRepository workspaceRepository;
    private RbacService rbacService;
    private TeamTokenService teamTokenService;
    private JobRepository jobRepository;
    private PolicyWorkspaceAccessService accessService;

    private UUID orgId;
    private UUID wsId;

    @BeforeEach
    void setUp() {
        teamRepository = Mockito.mock(TeamRepository.class);
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        rbacService = Mockito.mock(RbacService.class);
        teamTokenService = Mockito.mock(TeamTokenService.class);

        orgId = UUID.randomUUID();
        wsId = UUID.randomUUID();

        // Job 42 runs in the workspace of these tests
        Organization organization = new Organization();
        organization.setId(orgId);
        Workspace jobWorkspace = new Workspace();
        jobWorkspace.setId(wsId);
        jobWorkspace.setOrganization(organization);
        Job job = new Job();
        job.setId(42);
        job.setOrganization(organization);
        job.setWorkspace(jobWorkspace);
        jobRepository = Mockito.mock(JobRepository.class);
        when(jobRepository.findById(42)).thenReturn(Optional.of(job));

        accessService = new PolicyWorkspaceAccessService(
                teamRepository,
                workspaceRepository,
                rbacService,
                teamTokenService,
                new ExecutorServiceScope(jobRepository),
                "TERRAKUBE_ADMIN"
        );
    }

    @Test
    void testNullAuthenticationReturnsFalse() {
        assertFalse(accessService.hasPolicyEvaluationPermission(null, orgId.toString(), wsId.toString()));
    }

    // GHSA-jh8m-j8wq-fx4j: the executor service token is for the workspace of the job it names
    @Test
    void testExecutorServiceTokenOfAJobInTheWorkspaceReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "jobId", "42"
        ));

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
        // The workspace and the organization are both read from one lookup of the job
        Mockito.verify(jobRepository, Mockito.times(1)).findById(42);
    }

    @Test
    void testExecutorServiceTokenOfAJobInAnotherWorkspaceReturnsFalse() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "jobId", "42"
        ));

        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), UUID.randomUUID().toString()));
        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, UUID.randomUUID().toString(), wsId.toString()));
    }

    @Test
    void testExecutorServiceTokenWithoutAJobReturnsFalse() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)"
        ));

        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testWorkspaceExecutorTokenMatchingReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "workspaceId", wsId.toString(),
                "organizationId", orgId.toString()
        ));

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testWorkspaceExecutorTokenCrossWorkspaceReturnsFalse() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of(
                "iss", "TerrakubeInternal",
                "workspaceId", UUID.randomUUID().toString(),
                "organizationId", orgId.toString()
        ));

        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testUnknownInternalTokenFailsClosed() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "TerrakubeInternal"));

        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testSuperUserReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "https://idp.example.com"));
        when(teamTokenService.getCurrentGroups(jwt)).thenReturn(List.of("TERRAKUBE_ADMIN"));

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testOrgLevelManageWorkspaceReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "https://idp.example.com"));
        when(teamTokenService.getCurrentGroups(jwt)).thenReturn(List.of("dev-team"));

        Team team = new Team();
        team.setName("dev-team");
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("dev-team"))).thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testOrgLevelPlanJobReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "https://idp.example.com"));
        when(teamTokenService.getCurrentGroups(jwt)).thenReturn(List.of("plan-team"));

        Team team = new Team();
        team.setName("plan-team");
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("plan-team"))).thenReturn(List.of(team));
        when(rbacService.canPlanJob(team)).thenReturn(true);

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testWorkspaceLevelAccessReturnsTrue() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "https://idp.example.com"));
        when(teamTokenService.getCurrentGroups(jwt)).thenReturn(List.of("ws-operators"));

        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("ws-operators"))).thenReturn(List.of());

        Workspace ws = new Workspace();
        Access access = new Access();
        access.setName("ws-operators");
        ws.setAccess(List.of(access));

        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(ws));
        when(rbacService.canPlanJob(access)).thenReturn(true);

        assertTrue(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }

    @Test
    void testNoPermissionsReturnsFalse() {
        JwtAuthenticationToken jwt = Mockito.mock(JwtAuthenticationToken.class);
        when(jwt.getTokenAttributes()).thenReturn(Map.of("iss", "https://idp.example.com"));
        when(teamTokenService.getCurrentGroups(jwt)).thenReturn(List.of("viewer-team"));

        Team team = new Team();
        team.setName("viewer-team");
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("viewer-team"))).thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(false);
        when(rbacService.canPlanJob(team)).thenReturn(false);

        Workspace ws = new Workspace();
        ws.setAccess(List.of());
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(ws));

        assertFalse(accessService.hasPolicyEvaluationPermission(jwt, orgId.toString(), wsId.toString()));
    }
}
