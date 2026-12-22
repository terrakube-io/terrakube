package io.terrakube.api.plugin.security.drift;

import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorkspaceDriftAccessServiceTest {

    private TeamRepository teamRepository;
    private WorkspaceRepository workspaceRepository;
    private RbacService rbacService;
    private TeamTokenService teamTokenService;
    private WorkspaceDriftAccessService service;

    private UUID orgId;
    private UUID otherOrgId;
    private UUID wsId;
    private Workspace workspace;

    @BeforeEach
    void setUp() {
        teamRepository = Mockito.mock(TeamRepository.class);
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        rbacService = Mockito.mock(RbacService.class);
        teamTokenService = Mockito.mock(TeamTokenService.class);
        service = new WorkspaceDriftAccessService(
                teamRepository, workspaceRepository, rbacService, teamTokenService, "SUPER_ADMINS");

        orgId = UUID.randomUUID();
        otherOrgId = UUID.randomUUID();
        wsId = UUID.randomUUID();

        Organization org = new Organization();
        org.setId(orgId);
        workspace = new Workspace();
        workspace.setId(wsId);
        workspace.setOrganization(org);
    }

    private JwtAuthenticationToken jwtAuth(String issuer, String subject, String workspaceClaim) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "none")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("iss", issuer)
                .subject(subject);
        if (workspaceClaim != null) {
            builder.claim("workspaceId", workspaceClaim);
        }
        return new JwtAuthenticationToken(builder.build());
    }

    @Test
    void rejectsInternalTokensIncludingExecutorAndUnknownInternalTokens() {
        JwtAuthenticationToken executorToken = jwtAuth("TerrakubeInternal", "TerrakubeInternal (EXECUTOR)", null);
        JwtAuthenticationToken runnerToken = jwtAuth("TerrakubeInternal", "runner", wsId.toString());

        assertThat(service.hasDriftCheckPermission(executorToken, orgId.toString(), wsId.toString())).isFalse();
        assertThat(service.hasDriftManagePermission(runnerToken, orgId.toString(), wsId.toString())).isFalse();
        verifyNoInteractions(workspaceRepository, teamRepository);
    }

    @Test
    void deniesCrossOrgAccessEvenForOrgAdminTeamsBeforeCheckingTeams() {
        JwtAuthenticationToken user = jwtAuth("https://dex.local", "alice", null);
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("OTHER_ORG_ADMINS"));
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(workspace));

        assertThat(service.hasDriftCheckPermission(user, otherOrgId.toString(), wsId.toString())).isFalse();
        verifyNoInteractions(teamRepository);
    }

    @Test
    void planOnlyUserCanTriggerCheckButCannotResumeDriftDetection() {
        JwtAuthenticationToken user = jwtAuth("https://dex.local", "planner", null);
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("PLANNERS"));
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(workspace));

        Team planTeam = new Team();
        planTeam.setName("PLANNERS");
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("PLANNERS"))).thenReturn(List.of(planTeam));
        when(rbacService.canManageWorkspace(planTeam)).thenReturn(false);
        when(rbacService.canPlanJob(planTeam)).thenReturn(true);

        assertThat(service.hasDriftCheckPermission(user, orgId.toString(), wsId.toString())).isTrue();
        assertThat(service.hasDriftManagePermission(user, orgId.toString(), wsId.toString())).isFalse();

        // When auto-remediation is enabled, plan-only users cannot trigger checks that start unattended applies
        workspace.setDriftAutoRemediate(true);
        assertThat(service.hasDriftCheckPermission(user, orgId.toString(), wsId.toString())).isFalse();
    }

    @Test
    void grantsManageAndCheckViaWorkspaceOrProjectAccess() {
        JwtAuthenticationToken user = jwtAuth("https://dex.local", "ws-mgr", null);
        when(teamTokenService.getCurrentGroups(user)).thenReturn(List.of("WS_MANAGERS"));
        when(workspaceRepository.findById(wsId)).thenReturn(Optional.of(workspace));
        when(teamRepository.findAllByOrganizationIdAndNameIn(orgId, List.of("WS_MANAGERS"))).thenReturn(List.of());

        Access access = new Access();
        access.setName("WS_MANAGERS");
        workspace.setAccess(List.of(access));
        when(rbacService.canManageWorkspace(access)).thenReturn(true);
        assertThat(service.hasDriftCheckPermission(user, orgId.toString(), wsId.toString())).isFalse();
        when(rbacService.canPlanJob(access)).thenReturn(true);

        assertThat(service.hasDriftManagePermission(user, orgId.toString(), wsId.toString())).isTrue();
        assertThat(service.hasDriftCheckPermission(user, orgId.toString(), wsId.toString())).isTrue();

        workspace.setAccess(List.of());
        Project project = new Project();
        ProjectAccess pa = new ProjectAccess();
        pa.setName("WS_MANAGERS");
        project.setProjectAccess(List.of(pa));
        workspace.setProject(project);
        when(rbacService.canManageWorkspace(pa)).thenReturn(true);

        assertThat(service.hasDriftManagePermission(user, orgId.toString(), wsId.toString())).isTrue();
    }
}
