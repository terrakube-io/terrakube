package io.terrakube.api.plugin.importer.tfcloud.services;

import io.terrakube.api.plugin.importer.tfcloud.WorkspaceImportRequest;
import io.terrakube.api.plugin.security.federated.FederatedLookupService;
import io.terrakube.api.plugin.security.groups.dex.DexGroupServiceImpl;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.federated.Federated;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TfCloudImportAccessServiceTest {

    private static final String INSTANCE_OWNER = "TERRAKUBE_ADMIN";

    private OrganizationRepository organizationRepository;
    private TeamRepository teamRepository;
    private VcsRepository vcsRepository;
    private RbacService rbacService;
    private FederatedLookupService federatedLookupService;
    private TfCloudImportAccessService accessService;

    @BeforeEach
    void setUp() {
        organizationRepository = mock(OrganizationRepository.class);
        teamRepository = mock(TeamRepository.class);
        vcsRepository = mock(VcsRepository.class);
        rbacService = mock(RbacService.class);
        federatedLookupService = mock(FederatedLookupService.class);

        accessService = new TfCloudImportAccessService(
                organizationRepository,
                teamRepository,
                vcsRepository,
                rbacService,
                new DexGroupServiceImpl(null, null, null, federatedLookupService),
                INSTANCE_OWNER
        );
    }

    private JwtAuthenticationToken createAuthToken(List<String> groups) {
        return createAuthToken("https://dex.example.com", "user@example.com", groups);
    }

    private JwtAuthenticationToken createAuthToken(String issuer, String subject, List<String> groups) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", issuer)
                .claim("sub", subject);
        if (groups != null) {
            builder.claim("groups", groups);
        }
        return new JwtAuthenticationToken(builder.build());
    }

    private WorkspaceImportRequest createRequest(String organizationId, String vcsId) {
        WorkspaceImportRequest request = new WorkspaceImportRequest();
        request.setOrganizationId(organizationId);
        request.setVcsId(vcsId);
        request.setName("imported-ws");
        request.setTerraformVersion("1.9.5");
        return request;
    }

    private Organization createOrg(UUID id) {
        Organization org = new Organization();
        org.setId(id);
        org.setName("org-" + id);
        return org;
    }

    private Vcs createVcs(UUID id, Organization org) {
        Vcs vcs = new Vcs();
        vcs.setId(id);
        vcs.setName("vcs-" + id);
        vcs.setOrganization(org);
        return vcs;
    }

    @Test
    void testNullAuthOrRequestOrInvalidOrganizationDenied() {
        UUID orgId = UUID.randomUUID();
        JwtAuthenticationToken auth = createAuthToken(List.of("ORG_MANAGERS"));

        assertFalse(accessService.canImportWorkspace(null, createRequest(orgId.toString(), null)));
        assertFalse(accessService.canImportWorkspace(auth, null));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(null, null)));
        assertFalse(accessService.canImportWorkspace(auth, createRequest("   ", null)));
        assertFalse(accessService.canImportWorkspace(auth, createRequest("not-a-uuid", null)));

        when(organizationRepository.findById(orgId)).thenReturn(Optional.empty());
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), null)));
    }

    @Test
    void testOrgTeamWithManageWorkspaceAllowed() {
        UUID orgId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        Team team = new Team();
        team.setName("ORG_MANAGERS");

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("ORG_MANAGERS"))))
                .thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        JwtAuthenticationToken auth = createAuthToken(List.of("ORG_MANAGERS"));
        assertTrue(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), null)));
    }

    @Test
    void testOrgTeamWithoutManageWorkspaceDenied() {
        UUID orgId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        Team team = new Team();
        team.setName("READ_ONLY_TEAM");

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("READ_ONLY_TEAM"))))
                .thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(false);

        JwtAuthenticationToken auth = createAuthToken(List.of("READ_ONLY_TEAM"));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), null)));
    }

    @Test
    void testCrossOrgAdminDenied() {
        UUID orgBId = UUID.randomUUID();
        Organization orgB = createOrg(orgBId);

        when(organizationRepository.findById(orgBId)).thenReturn(Optional.of(orgB));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgBId), eq(List.of("ORG_A_ADMIN"))))
                .thenReturn(Collections.emptyList());

        JwtAuthenticationToken auth = createAuthToken(List.of("ORG_A_ADMIN"));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgBId.toString(), null)));
    }

    @Test
    void testAuthorizedUserWithSameOrgVcsAllowed() {
        UUID orgId = UUID.randomUUID();
        UUID vcsId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        Vcs vcs = createVcs(vcsId, org);
        Team team = new Team();
        team.setName("ORG_MANAGERS");

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("ORG_MANAGERS"))))
                .thenReturn(List.of(team));
        when(rbacService.canManageWorkspace(team)).thenReturn(true);
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));

        JwtAuthenticationToken auth = createAuthToken(List.of("ORG_MANAGERS"));
        assertTrue(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), vcsId.toString())));
    }

    @Test
    void testAuthorizedUserWithCrossOrgVcsDenied() {
        UUID orgAId = UUID.randomUUID();
        UUID orgBId = UUID.randomUUID();
        UUID vcsBId = UUID.randomUUID();
        Organization orgA = createOrg(orgAId);
        Organization orgB = createOrg(orgBId);
        Vcs vcsB = createVcs(vcsBId, orgB);
        Team teamA = new Team();
        teamA.setName("ORG_A_MANAGERS");

        when(organizationRepository.findById(orgAId)).thenReturn(Optional.of(orgA));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgAId), eq(List.of("ORG_A_MANAGERS"))))
                .thenReturn(List.of(teamA));
        when(rbacService.canManageWorkspace(teamA)).thenReturn(true);
        when(vcsRepository.findById(vcsBId)).thenReturn(Optional.of(vcsB));

        JwtAuthenticationToken auth = createAuthToken(List.of("ORG_A_MANAGERS"));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgAId.toString(), vcsBId.toString())));
    }

    @Test
    void testSuperuserAllowedForValidOrgAndSameOrgVcs() {
        UUID orgId = UUID.randomUUID();
        UUID vcsId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        Vcs vcs = createVcs(vcsId, org);

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));

        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertTrue(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), null)));
        assertTrue(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), vcsId.toString())));
    }

    @Test
    void testSuperuserDeniedForCrossOrgVcs() {
        UUID orgAId = UUID.randomUUID();
        UUID orgBId = UUID.randomUUID();
        UUID vcsBId = UUID.randomUUID();
        Organization orgA = createOrg(orgAId);
        Organization orgB = createOrg(orgBId);
        Vcs vcsB = createVcs(vcsBId, orgB);

        when(organizationRepository.findById(orgAId)).thenReturn(Optional.of(orgA));
        when(vcsRepository.findById(vcsBId)).thenReturn(Optional.of(vcsB));

        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgAId.toString(), vcsBId.toString())));
    }

    @Test
    void testMissingOrMalformedVcsIdDenied() {
        UUID orgId = UUID.randomUUID();
        UUID missingVcsId = UUID.randomUUID();
        Organization org = createOrg(orgId);

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(vcsRepository.findById(missingVcsId)).thenReturn(Optional.empty());

        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), "not-a-uuid")));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), missingVcsId.toString())));
    }

    @Test
    void testFederatedTokenWithSpoofedSuperuserGroupDenied() {
        UUID orgId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        Federated federated = new Federated();
        federated.setName("CI_TEAM");

        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));
        when(federatedLookupService.findAllAuthorized(any())).thenReturn(List.of(federated));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("CI_TEAM"))))
                .thenReturn(Collections.emptyList());

        JwtAuthenticationToken auth = createAuthToken(List.of(INSTANCE_OWNER));
        assertFalse(accessService.canImportWorkspace(auth, createRequest(orgId.toString(), null)));
    }

    @Test
    void testInternalMachineTokensDenied() {
        UUID orgId = UUID.randomUUID();
        Organization org = createOrg(orgId);
        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));

        JwtAuthenticationToken legacyInternal = createAuthToken(
                "TerrakubeInternal", "TerrakubeInternal (TOKEN)", List.of(INSTANCE_OWNER));
        assertFalse(accessService.canImportWorkspace(legacyInternal, createRequest(orgId.toString(), null)));

        Jwt executorJwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("sub", "TerrakubeInternal (TOKEN)")
                .claim("workspaceId", UUID.randomUUID().toString())
                .claim("groups", List.of(INSTANCE_OWNER))
                .build();
        assertFalse(accessService.canImportWorkspace(
                new JwtAuthenticationToken(executorJwt), createRequest(orgId.toString(), null)));

        verify(teamRepository, never()).findAllByOrganizationIdAndNameIn(any(), anyList());
    }
}
