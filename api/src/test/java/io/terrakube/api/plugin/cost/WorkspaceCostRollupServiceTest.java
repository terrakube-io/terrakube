package io.terrakube.api.plugin.cost;

import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.team.Team;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkspaceCostRollupServiceTest {

    private OrganizationRepository organizationRepository;
    private ProjectRepository projectRepository;
    private WorkspaceRepository workspaceRepository;
    private TeamRepository teamRepository;
    private AuthenticatedUser authenticatedUser;
    private GroupService groupService;
    private RbacService rbacService;
    private WorkspaceCostRollupService service;

    private UUID orgId;
    private Organization org;
    private Project prodProject;
    private Project devProject;

    @BeforeEach
    void setUp() {
        organizationRepository = mock(OrganizationRepository.class);
        projectRepository = mock(ProjectRepository.class);
        workspaceRepository = mock(WorkspaceRepository.class);
        teamRepository = mock(TeamRepository.class);
        authenticatedUser = mock(AuthenticatedUser.class);
        groupService = mock(GroupService.class);
        rbacService = mock(RbacService.class);

        service = new WorkspaceCostRollupService(
                organizationRepository,
                projectRepository,
                workspaceRepository,
                teamRepository,
                authenticatedUser,
                groupService,
                rbacService
        );

        orgId = UUID.randomUUID();
        org = new Organization();
        org.setId(orgId);
        org.setName("finops-org");
        when(organizationRepository.findById(orgId)).thenReturn(Optional.of(org));

        prodProject = new Project();
        prodProject.setId(UUID.randomUUID());
        prodProject.setName("Production");
        prodProject.setOrganization(org);

        devProject = new Project();
        devProject.setId(UUID.randomUUID());
        devProject.setName("Development");
        devProject.setOrganization(org);

        when(projectRepository.findById(prodProject.getId())).thenReturn(Optional.of(prodProject));
        when(projectRepository.findById(devProject.getId())).thenReturn(Optional.of(devProject));
    }

    @Test
    void aggregatesAllVisibleWorkspacesAcrossCurrenciesAndProjectsSortedByPricedCountThenName() {
        Authentication auth = userAuth("finops-admins");
        when(authenticatedUser.isSuperUser(any())).thenReturn(false);
        when(groupService.getEffectiveGroups(any())).thenReturn(Set.of("finops-admins"));

        Team adminTeam = new Team();
        adminTeam.setName("finops-admins");
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), any())).thenReturn(List.of(adminTeam));
        when(rbacService.canManageWorkspace(adminTeam)).thenReturn(true);

        when(workspaceRepository.aggregateOrganizationCostsForGroups(
                eq(orgId), eq(Set.of("finops-admins")), eq(true), eq(true)))
                .thenReturn(List.of(
                        row(prodProject.getId(), "Production", "USD", 2, 2, new BigDecimal("1500.75")),
                        row(devProject.getId(), "Development", "EUR", 2, 1, new BigDecimal("210.00")),
                        row(null, null, "USD", 1, 1, new BigDecimal("50.00"))
                ));

        WorkspaceCostRollupResponse response = service.getCostSummary(orgId.toString(), null, auth);

        assertThat(response.organizationId()).isEqualTo(orgId.toString());
        assertThat(response.projectId()).isNull();
        assertThat(response.totalWorkspaces()).isEqualTo(5);
        assertThat(response.pricedWorkspaces()).isEqualTo(4);
        assertThat(response.estimated()).isTrue();

        assertThat(response.currencyTotals()).hasSize(2);
        assertThat(response.currencyTotals().get(0).currency()).isEqualTo("USD");
        assertThat(response.currencyTotals().get(0).totalMonthlyCost()).isEqualByComparingTo("1550.75");
        assertThat(response.currencyTotals().get(0).pricedCount()).isEqualTo(3);
        assertThat(response.currencyTotals().get(1).currency()).isEqualTo("EUR");
        assertThat(response.currencyTotals().get(1).totalMonthlyCost()).isEqualByComparingTo("210.00");
        assertThat(response.currencyTotals().get(1).pricedCount()).isEqualTo(1);

        // Sorted by pricedCount desc (2 -> 1 -> 1), then projectName asc ("Development" before "Unassigned")
        assertThat(response.projectTotals()).hasSize(3);
        assertThat(response.projectTotals().get(0).projectName()).isEqualTo("Production");
        assertThat(response.projectTotals().get(0).pricedCount()).isEqualTo(2);
        assertThat(response.projectTotals().get(1).projectName()).isEqualTo("Development");
        assertThat(response.projectTotals().get(2).projectName()).isEqualTo("Unassigned");
        assertThat(response.projectTotals().get(2).projectId()).isNull();
    }

    @Test
    void passesGroupAndRbacFlagsToAggregateQueryAndIgnoresUnpricedBucketsInCurrencyTotals() {
        Authentication auth = userAuth("dev-readers");
        when(authenticatedUser.isSuperUser(any())).thenReturn(false);
        when(groupService.getEffectiveGroups(any())).thenReturn(Set.of("dev-readers"));

        Team readOnlyTeam = new Team();
        readOnlyTeam.setName("dev-readers");
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), any())).thenReturn(List.of(readOnlyTeam));
        when(rbacService.canManageWorkspace(readOnlyTeam)).thenReturn(false);
        when(groupService.isMemberWithProjectAccess(any(), eq(org))).thenReturn(true);

        when(workspaceRepository.findAccessibleProjectIds(eq(orgId), eq(Set.of("dev-readers"))))
                .thenReturn(Set.of(prodProject.getId()));
        when(workspaceRepository.aggregateOrganizationCostsForGroups(
                eq(orgId), eq(Set.of("dev-readers")), eq(true), eq(false)))
                .thenReturn(List.of(
                        row(prodProject.getId(), "Production", "USD", 1, 1, new BigDecimal("100.00")),
                        row(devProject.getId(), "Development", "EUR", 2, 1, new BigDecimal("500.00"))
                ));

        WorkspaceCostRollupResponse response = service.getCostSummary(orgId.toString(), null, auth);

        assertThat(response.totalWorkspaces()).isEqualTo(3);
        assertThat(response.pricedWorkspaces()).isEqualTo(2);
        // Equal pricedCount (1 vs 1) sorts alphabetically by currency code ("EUR" before "USD"), not by raw amount.
        assertThat(response.currencyTotals()).hasSize(2);
        assertThat(response.currencyTotals().get(0).currency()).isEqualTo("EUR");
        assertThat(response.currencyTotals().get(1).currency()).isEqualTo("USD");
        // Unreadable project ("Development") is masked as "Other" with null projectId.
        assertThat(response.projectTotals()).hasSize(2);
        assertThat(response.projectTotals())
                .anySatisfy(pt -> {
                    assertThat(pt.projectId()).isNull();
                    assertThat(pt.projectName()).isEqualTo("Other");
                })
                .anySatisfy(pt -> {
                    assertThat(pt.projectId()).isEqualTo(prodProject.getId().toString());
                    assertThat(pt.projectName()).isEqualTo("Production");
                });
    }

    @Test
    void filtersByProjectIdAndRejectsCrossOrgProject() {
        Authentication auth = userAuth("platform");
        when(authenticatedUser.isSuperUser(any())).thenReturn(true);

        when(workspaceRepository.aggregateProjectCostsForSuperUser(orgId, prodProject.getId()))
                .thenReturn(List.of(row(prodProject.getId(), "Production", "USD", 1, 1, new BigDecimal("500.00"))));

        WorkspaceCostRollupResponse response = service.getCostSummary(orgId.toString(), prodProject.getId().toString(), auth);
        assertThat(response.projectId()).isEqualTo(prodProject.getId().toString());
        assertThat(response.totalWorkspaces()).isEqualTo(1);
        assertThat(response.currencyTotals().get(0).totalMonthlyCost()).isEqualByComparingTo("500.00");

        Organization otherOrg = new Organization();
        otherOrg.setId(UUID.randomUUID());
        Project foreignProject = new Project();
        foreignProject.setId(UUID.randomUUID());
        foreignProject.setOrganization(otherOrg);
        when(projectRepository.findById(foreignProject.getId())).thenReturn(Optional.of(foreignProject));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary(orgId.toString(), foreignProject.getId().toString(), auth));
        assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void failsClosedForMissingAuthInternalTokensAndUnauthorizedUsers() {
        ResponseStatusException unauth = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary(orgId.toString(), null, null));
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        Jwt executorJwt = Jwt.withTokenValue("tok")
                .header("alg", "none")
                .claim("iss", InternalTokenClassifier.INTERNAL_ISSUER)
                .claim("sub", InternalTokenClassifier.SUBJECT_EXECUTOR)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        ResponseStatusException internalEx = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary(orgId.toString(), null, new JwtAuthenticationToken(executorJwt)));
        assertThat(internalEx.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Authentication outsider = userAuth("other-group");
        when(authenticatedUser.isSuperUser(any())).thenReturn(false);
        when(groupService.getEffectiveGroups(any())).thenReturn(Set.of("other-group"));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), any())).thenReturn(List.of());
        when(groupService.isMemberWithProjectAccess(any(), eq(org))).thenReturn(false);
        when(groupService.isMemberWithLimitedAccessV2(any(), eq(org))).thenReturn(false);

        ResponseStatusException notFoundForOutsider = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary(orgId.toString(), null, outsider));
        assertThat(notFoundForOutsider.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void supportsUnassignedProjectFilterAndSortsCurrenciesByPricedCountNotAmount() {
        Authentication auth = userAuth("platform");
        when(authenticatedUser.isSuperUser(any())).thenReturn(true);

        when(workspaceRepository.aggregateUnassignedCostsForSuperUser(orgId))
                .thenReturn(List.of(
                        row(null, null, "USD", 2, 2, new BigDecimal("40.00")),
                        row(null, null, "EUR", 1, 1, new BigDecimal("9000.00"))
                ));

        WorkspaceCostRollupResponse response = service.getCostSummary(orgId.toString(), "__unassigned__", auth);
        assertThat(response.projectId()).isEqualTo("__unassigned__");
        assertThat(response.totalWorkspaces()).isEqualTo(3);
        assertThat(response.pricedWorkspaces()).isEqualTo(3);
        assertThat(response.currencyTotals().get(0).currency()).isEqualTo("USD");
        assertThat(response.currencyTotals().get(1).currency()).isEqualTo("EUR");
        assertThat(response.projectTotals()).singleElement().satisfies(pt -> {
            assertThat(pt.projectId()).isNull();
            assertThat(pt.projectName()).isEqualTo("Unassigned");
        });
    }

    @Test
    void rejectsInvalidUuidsWithBadRequest() {
        Authentication auth = userAuth("admins");
        ResponseStatusException badOrg = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary("not-a-uuid", null, auth));
        assertThat(badOrg.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseStatusException badProj = assertThrows(ResponseStatusException.class,
                () -> service.getCostSummary(orgId.toString(), "bad-project", auth));
        assertThat(badProj.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private Authentication userAuth(String group) {
        Jwt jwt = Jwt.withTokenValue("user-jwt")
                .header("alg", "none")
                .claim("iss", "https://dex.example.com")
                .claim("sub", "user-1")
                .claim("groups", List.of(group))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    private static WorkspaceRepository.WorkspaceCostAggregate row(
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
