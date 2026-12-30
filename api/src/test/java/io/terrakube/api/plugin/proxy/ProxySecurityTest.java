package io.terrakube.api.plugin.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.plugin.security.federated.FederatedLookupService;
import io.terrakube.api.plugin.security.groups.dex.DexGroupServiceImpl;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.federated.Federated;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.parameters.Variable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.net.URI;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProxySecurityTest {

    private WorkspaceRepository workspaceRepository;
    private VariableRepository variableRepository;
    private GlobalVarRepository globalVarRepository;
    private DestinationUrlValidator destinationUrlValidator;
    private TeamRepository teamRepository;
    private RbacService rbacService;
    private FederatedLookupService federatedLookupService;

    private ProxyService proxyService;
    private ProxyAccessService proxyAccessService;

    private static final String INSTANCE_OWNER = "TERRAKUBE_ADMIN";

    @BeforeEach
    void setUp() {
        workspaceRepository = mock(WorkspaceRepository.class);
        variableRepository = mock(VariableRepository.class);
        globalVarRepository = mock(GlobalVarRepository.class);
        destinationUrlValidator = mock(DestinationUrlValidator.class);
        teamRepository = mock(TeamRepository.class);
        rbacService = mock(RbacService.class);
        federatedLookupService = mock(FederatedLookupService.class);

        proxyAccessService = new ProxyAccessService(workspaceRepository, teamRepository, rbacService,
                new DexGroupServiceImpl(null, null, null, federatedLookupService), INSTANCE_OWNER);
        proxyService = new ProxyService(workspaceRepository, proxyAccessService, variableRepository, globalVarRepository,
                destinationUrlValidator, new ObjectMapper(), mock(PlatformTransactionManager.class),
                mock(ProxyTransport.class), new ProxyRequestLimiter(4, 120, 12, 8, 240, 24));
    }

    @AfterEach
    void clearCaller() {
        SecurityContextHolder.clearContext();
    }

    private JwtAuthenticationToken createAuthToken(List<String> groups) {
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("sub", "user@example.com")
                .claim("groups", groups)
                .build();
        return new JwtAuthenticationToken(jwt, List.of());
    }

    @Test
    void testAccessDeniedForNonMember() {
        UUID workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        workspace.setOrganization(org);

        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(org.getId()), anyList())).thenReturn(Collections.emptyList());

        JwtAuthenticationToken auth = createAuthToken(List.of("OTHER_TEAM"));
        assertFalse(proxyAccessService.hasProxyPermission(auth, workspaceId));
    }

    @Test
    void testAccessAllowedForOrgAdmin() {
        UUID workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        workspace.setOrganization(org);

        Team team = mock(Team.class);
        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(org.getId()), eq(List.of("DEV_TEAM"))))
                .thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        JwtAuthenticationToken auth = createAuthToken(List.of("DEV_TEAM"));
        assertTrue(proxyAccessService.hasProxyPermission(auth, workspaceId));
        assertTrue(proxyAccessService.canReadGlobalVariables(auth, org));
    }

    @Test
    void testAccessAllowedForWorkspaceAccessTeam() {
        UUID workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        workspace.setOrganization(org);

        Access access = new Access();
        access.setName("WORKSPACE_TEAM");
        workspace.setAccess(List.of(access));

        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(org.getId()), anyList())).thenReturn(Collections.emptyList());
        when(rbacService.canManageWorkspace(access)).thenReturn(true);

        JwtAuthenticationToken auth = createAuthToken(List.of("WORKSPACE_TEAM"));
        assertTrue(proxyAccessService.hasProxyPermission(auth, workspaceId));
        SecurityContextHolder.getContext().setAuthentication(auth);
        assertTrue(proxyService.fetchWorkspaceVars(workspaceId).isEmpty());
        verifyNoInteractions(globalVarRepository);
    }

    @Test
    void projectAccessMayUseLocalVariablesButNeverLoadsGlobals() {
        UUID id = UUID.randomUUID();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        ProjectAccess grant = new ProjectAccess();
        grant.setName("PROJECT_TEAM");
        Project project = new Project();
        project.setProjectAccess(List.of(grant));
        Workspace workspace = new Workspace();
        workspace.setProject(project);
        workspace.setOrganization(org);
        when(workspaceRepository.findById(id)).thenReturn(Optional.of(workspace));
        when(rbacService.canManageWorkspace(grant)).thenReturn(true);
        Variable local = new Variable();
        local.setKey("REGION");
        local.setValue("local");
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(local)));
        var auth = createAuthToken(List.of("PROJECT_TEAM"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        assertTrue(proxyAccessService.hasProxyPermission(auth, id));
        assertEquals(Map.of("REGION", new ProxyService.ResolvedVar("local", false)), proxyService.fetchWorkspaceVars(id));
        verifyNoInteractions(globalVarRepository);
    }

    @Test
    void testAccessAllowedForInstanceSuperuser() {
        UUID workspaceId = UUID.randomUUID();
        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertTrue(proxyAccessService.hasProxyPermission(auth, workspaceId));
    }

    @Test
    void testFederatedTokenWithInstanceOwnerGroupsClaimIsNotSuperuser() {
        // The external identity provider decides the groups claim; the token acts as its credential only
        Federated federated = new Federated();
        federated.setName("CI_TEAM");
        when(federatedLookupService.findAllAuthorized(any())).thenReturn(List.of(federated));
        UUID workspaceId = UUID.randomUUID();
        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.empty());

        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertFalse(proxyAccessService.hasProxyPermission(auth, workspaceId));
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        assertFalse(proxyAccessService.canReadGlobalVariables(auth, org));
        verify(teamRepository).findAllByOrganizationIdAndNameIn(org.getId(), List.of("CI_TEAM"));
    }

    @Test
    void globalReadsRequireAnAuthenticatedCallerAndAnOrganization() {
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        var owner = createAuthToken(List.of(INSTANCE_OWNER));
        assertFalse(proxyAccessService.canReadGlobalVariables(null, org));
        assertFalse(proxyAccessService.canReadGlobalVariables(owner, null));
        assertFalse(proxyAccessService.canReadGlobalVariables(owner, new Organization()));
        assertTrue(proxyAccessService.canReadGlobalVariables(owner, org));
        owner.setAuthenticated(false);
        assertFalse(proxyAccessService.canReadGlobalVariables(owner, org));
        verifyNoInteractions(teamRepository);
    }

    @Test
    void testSensitiveVariableInUrlIsStrictlyBlocked() {
        UUID workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        workspace.setOrganization(org);

        Variable sensitiveVar = new Variable();
        sensitiveVar.setKey("SECRET_KEY");
        sensitiveVar.setValue("sensitive-token-12345");
        sensitiveVar.setSensitive(true);

        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(sensitiveVar)));

        RequestEntity<String> request = RequestEntity.method(HttpMethod.GET, URI.create("http://localhost/proxy/v1")).body("");
        ResponseEntity<String> response = proxyService.proxyRequest(
                request,
                "https://api.external.com/test?token={{var.SECRET_KEY}}",
                null,
                workspaceId
        );

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("Sensitive variable substitution is strictly forbidden in proxy requests", response.getBody());
        verifyNoInteractions(destinationUrlValidator);
        verifyNoInteractions(globalVarRepository);
    }

    @Test
    void testNonSensitiveVariableInUrlIsAllowed() {
        Map<String, ProxyService.ResolvedVar> vars = Map.of(
                "REGION", new ProxyService.ResolvedVar("us-east-1", false)
        );

        String result = proxyService.replaceVarsInUrl("https://api.external.com/{{var.REGION}}/deploy", vars);
        assertEquals("https://api.external.com/us-east-1/deploy", result);
    }

    @Test
    void proxyRejectsSensitiveVariablesFromBothScopes() {
        UUID id = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        SecurityContextHolder.getContext().setAuthentication(createAuthToken(List.of("ORG_READERS")));
        when(teamRepository.findAllByOrganizationIdAndNameIn(org.getId(), List.of("ORG_READERS")))
                .thenReturn(List.of(mock(Team.class)));
        workspace.setOrganization(org);
        when(workspaceRepository.findById(id)).thenReturn(Optional.of(workspace));

        Globalvar global = new Globalvar();
        global.setKey("GLOBAL_KEY");
        global.setValue("private-value");
        global.setSensitive(true);
        when(globalVarRepository.findByOrganization(org)).thenReturn(List.of(global));

        Variable local = new Variable();
        local.setKey("LOCAL_KEY");
        local.setValue("private-value");
        local.setSensitive(true);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(local)));

        for (String key : List.of("GLOBAL_KEY", "LOCAL_KEY")) {
            assertNull(proxyService.fetchWorkspaceVars(id).get(key).value());
            assertBlockedEverywhere(id, key);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void sensitiveWorkspaceVariableShadowsPublicGlobalWithoutLoggingEither(CapturedOutput output) {
        UUID id = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        workspace.setOrganization(org);
        SecurityContextHolder.getContext().setAuthentication(createAuthToken(List.of(INSTANCE_OWNER)));
        when(workspaceRepository.findById(id)).thenReturn(Optional.of(workspace));
        Globalvar global = new Globalvar();
        global.setKey("SHARED_KEY");
        global.setValue("public-default");
        when(globalVarRepository.findByOrganization(org)).thenReturn(List.of(global));
        Variable local = new Variable();
        local.setKey("SHARED_KEY");
        local.setValue("workspace-secret");
        local.setSensitive(true);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(local)));

        assertBlockedEverywhere(id, "SHARED_KEY");
        verify(globalVarRepository, times(3)).findByOrganization(org);
        for (String location : List.of("URL", "headers", "body")) {
            assertTrue(output.getAll().contains("Blocked sensitive variable reference in proxy " + location + " for workspace " + id));
        }
        for (String redacted : List.of("SHARED_KEY", "public-default", "workspace-secret")) {
            assertFalse(output.getAll().contains(redacted));
        }
    }

    private void assertBlockedEverywhere(UUID id, String key) {
        String token = "{{var." + key + "}}";
        String url = "https://example.invalid/";
        assertRejected(id, url + token, null, "{}");
        assertRejected(id, url, "{\"Authorization\":\"Bearer " + token + "\"}", "{}");
        assertRejected(id, url, null, "{\"proxyBody\":\"prefix " + token + "\"}");
    }

    private void assertRejected(UUID id, String url, String headers, String body) {
        RequestEntity<String> request = RequestEntity.post(URI.create("http://localhost/proxy/v1")).body(body);
        ResponseEntity<String> response = proxyService.proxyRequest(request, url, headers, id);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("Sensitive variable substitution is strictly forbidden in proxy requests", response.getBody());
    }

    @Test
    void preservesPublicVariablesUnknownPlaceholdersAndLiteralValues() {
        Map<String, ProxyService.ResolvedVar> vars = Map.of(
                "PUBLIC", new ProxyService.ResolvedVar("a$1\\b", false),
                "SECRET", new ProxyService.ResolvedVar("private-value", true));
        assertEquals("Bearer a$1\\b {{var.UNKNOWN}}",
                proxyService.replaceVars("Bearer {{var.PUBLIC}} {{var.UNKNOWN}}", vars));
        assertThrows(IllegalArgumentException.class,
                () -> proxyService.replaceVars("{{var.PUBLIC}} {{var.SECRET}}", vars));
    }

    @Test
    void testSsrfDestinationBlocked() {
        UUID workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        Organization org = new Organization();
        workspace.setOrganization(org);

        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(Collections.emptyList()));
        doThrow(new RuntimeException("Blocked by policy")).when(destinationUrlValidator).validate("proxy", "http://169.254.169.254/latest/meta-data");

        RequestEntity<String> request = RequestEntity.method(HttpMethod.GET, URI.create("http://localhost/proxy/v1")).body("");
        ResponseEntity<String> response = proxyService.proxyRequest(
                request,
                "http://169.254.169.254/latest/meta-data",
                null,
                workspaceId
        );

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("Target URL destination is not allowed", response.getBody());
    }
}
