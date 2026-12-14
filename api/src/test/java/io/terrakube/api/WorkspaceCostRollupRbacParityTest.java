package io.terrakube.api;

import io.restassured.response.Response;
import io.terrakube.api.plugin.cost.WorkspaceCostWriter;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies 1:1 parity between Elide's {@code WorkspaceReadFilter} (/api/v1/organization/{id}/workspace)
 * and {@code WorkspaceCostRollupService}'s JPQL aggregate queries (/cost/v1/organization/{id}/cost-summary)
 * across superuser, org-admin, org-read-only, project-access, workspace-access, and outsider personas.
 */
class WorkspaceCostRollupRbacParityTest extends ServerApplicationTests {

    @Autowired
    private WorkspaceCostWriter workspaceCostWriter;

    @Autowired
    private ProjectAccessRepository projectAccessRepository;

    @Autowired
    private AccessRepository accessRepository;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Organization org;
    private Project alpha;
    private Project beta;

    private String suffix;
    private String adminGroup;
    private String readerGroup;
    private String projGroup;
    private String wsGroup;
    private String outsiderGroup;
    private final java.util.List<UUID> createdAccessIds = new java.util.ArrayList<>();
    private final java.util.List<UUID> createdProjectAccessIds = new java.util.ArrayList<>();
    private final java.util.List<UUID> createdWorkspaceIds = new java.util.ArrayList<>();
    private final java.util.List<UUID> createdProjectIds = new java.util.ArrayList<>();
    private final java.util.List<UUID> createdTeamIds = new java.util.ArrayList<>();

    @BeforeEach
    void seedTopology() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        adminGroup = "COST_ADMIN_" + suffix;
        readerGroup = "COST_READER_" + suffix;
        projGroup = "COST_PROJ_" + suffix;
        wsGroup = "COST_WS_" + suffix;
        outsiderGroup = "COST_OUTSIDER_" + suffix;

        org = new Organization();
        org.setName("cost-parity-org-" + suffix);
        org.setExecutionMode(io.terrakube.api.rs.ExecutionMode.remote);
        org = organizationRepository.saveAndFlush(org);

        Team adminTeam = teamRepository.saveAndFlush(buildTeam(adminGroup, "admin", true));
        createdTeamIds.add(adminTeam.getId());
        Team readerTeam = teamRepository.saveAndFlush(buildTeam(readerGroup, "read", false));
        createdTeamIds.add(readerTeam.getId());

        alpha = new Project();
        alpha.setName("Alpha-" + suffix);
        alpha.setOrganization(org);
        alpha = projectRepository.saveAndFlush(alpha);
        createdProjectIds.add(alpha.getId());

        ProjectAccess pa = new ProjectAccess();
        pa.setName(projGroup);
        pa.setRole("read");
        pa.setProject(alpha);
        pa = projectAccessRepository.saveAndFlush(pa);
        createdProjectAccessIds.add(pa.getId());

        beta = new Project();
        beta.setName("Beta-" + suffix);
        beta.setOrganization(org);
        beta = projectRepository.saveAndFlush(beta);
        createdProjectIds.add(beta.getId());

        // 1. Unassigned workspace ($10.00 USD)
        createWorkspace("ws-unassigned-" + suffix, null, new BigDecimal("10.00"), "USD", false);
        // 2. Alpha workspace priced ($100.00 USD)
        createWorkspace("ws-alpha-priced-" + suffix, alpha, new BigDecimal("100.00"), "USD", false);
        // 3. Alpha workspace unpriced
        createWorkspace("ws-alpha-unpriced-" + suffix, alpha, null, null, false);
        // 4. Beta workspace with Access grant for wsGroup ($250.00 USD)
        Workspace betaShared = createWorkspace("ws-beta-shared-" + suffix, beta, new BigDecimal("250.00"), "USD", false);
        Access wsAccess = new Access();
        wsAccess.setName(wsGroup);
        wsAccess.setRole("read");
        wsAccess.setWorkspace(betaShared);
        wsAccess = accessRepository.saveAndFlush(wsAccess);
        createdAccessIds.add(wsAccess.getId());
        // 5. Beta workspace without extra grants ($400.00 USD)
        createWorkspace("ws-beta-private-" + suffix, beta, new BigDecimal("400.00"), "USD", false);
        // 6. Deleted workspace ($9999.00 USD) - must be excluded for every persona including superuser
        createWorkspace("ws-deleted-" + suffix, alpha, new BigDecimal("9999.00"), "USD", true);
    }

    @AfterEach
    void cleanupTopology() {
        createdAccessIds.forEach(accessRepository::deleteById);
        createdAccessIds.clear();
        createdWorkspaceIds.forEach(id -> jdbcTemplate.update("DELETE FROM workspace WHERE id = ?", id.toString()));
        createdWorkspaceIds.clear();
        createdProjectAccessIds.forEach(projectAccessRepository::deleteById);
        createdProjectAccessIds.clear();
        createdProjectIds.forEach(projectRepository::deleteById);
        createdProjectIds.clear();
        createdTeamIds.forEach(teamRepository::deleteById);
        createdTeamIds.clear();
        if (org != null && org.getId() != null) {
            organizationRepository.deleteById(org.getId());
            org = null;
        }
    }

    @Test
    void rollupMatchesElideWorkspaceReadFilterForAllPersonas() {
        // Superuser ("TERRAKUBE_ADMIN"): sees all 5 non-deleted workspaces ($760.00)
        assertParityWithElide("TERRAKUBE_ADMIN", 5, 4, new BigDecimal("760.00"));

        // Org admin (manageWorkspace = true): sees all 5 non-deleted workspaces ($760.00)
        assertParityWithElide(adminGroup, 5, 4, new BigDecimal("760.00"));

        // Org read-only (manageWorkspace = false): sees only project-less workspace ($10.00)
        assertParityWithElide(readerGroup, 1, 1, new BigDecimal("10.00"));

        // ProjectAccess member on Alpha: sees 2 Alpha workspaces ($100.00)
        assertParityWithElide(projGroup, 2, 1, new BigDecimal("100.00"));

        // Workspace Access member on Beta shared: sees 1 Beta workspace ($250.00)
        assertParityWithElide(wsGroup, 1, 1, new BigDecimal("250.00"));

        // Outsider: 403 Forbidden from cost summary
        String outsiderPat = generatePAT(outsiderGroup);
        given()
                .header("Authorization", "Bearer " + outsiderPat)
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary")
                .then()
                .statusCode(HttpStatus.FORBIDDEN.value());

        // Project-scoped filter: projGroup sees Alpha (200 OK, $100.00), denied on Beta (403 Forbidden)
        String projPat = generatePAT(projGroup);
        Response alphaSummary = given()
                .header("Authorization", "Bearer " + projPat)
                .queryParam("projectId", alpha.getId().toString())
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary");
        alphaSummary.then().statusCode(HttpStatus.OK.value());
        assertThat(alphaSummary.jsonPath().getInt("totalWorkspaces")).isEqualTo(2);
        assertThat(alphaSummary.jsonPath().getInt("pricedWorkspaces")).isEqualTo(1);
        assertThat(new BigDecimal(alphaSummary.jsonPath().getString("currencyTotals[0].totalMonthlyCost")))
                .isEqualByComparingTo("100.00");

        given()
                .header("Authorization", "Bearer " + projPat)
                .queryParam("projectId", beta.getId().toString())
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary")
                .then()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    private void assertParityWithElide(
            String group,
            int expectedTotal,
            int expectedPriced,
            BigDecimal expectedUsdSum) {
        String pat = generatePAT(group);

        Response elideResp = given()
                .header("Authorization", "Bearer " + pat)
                .when()
                .get("/api/v1/organization/" + org.getId() + "/workspace");
        elideResp.then().statusCode(HttpStatus.OK.value());

        List<Map<String, Object>> elideWorkspaces = elideResp.jsonPath().getList("data");
        int elideTotal = elideWorkspaces.size();
        int elidePriced = 0;
        BigDecimal elideSum = BigDecimal.ZERO;
        for (Map<String, Object> item : elideWorkspaces) {
            @SuppressWarnings("unchecked")
            Map<String, Object> attrs = (Map<String, Object>) item.get("attributes");
            Object rawCost = attrs.get("currentMonthlyCost");
            if (rawCost != null) {
                elidePriced++;
                elideSum = elideSum.add(new BigDecimal(rawCost.toString()));
            }
        }

        Response costResp = given()
                .header("Authorization", "Bearer " + pat)
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary");
        costResp.then().statusCode(HttpStatus.OK.value());

        int rollupTotal = costResp.jsonPath().getInt("totalWorkspaces");
        int rollupPriced = costResp.jsonPath().getInt("pricedWorkspaces");
        BigDecimal rollupSum = new BigDecimal(costResp.jsonPath().getString("currencyTotals[0].totalMonthlyCost"));

        assertThat(elideTotal).as("Elide total for %s", group).isEqualTo(expectedTotal);
        assertThat(elidePriced).as("Elide priced for %s", group).isEqualTo(expectedPriced);
        assertThat(elideSum).as("Elide USD sum for %s", group).isEqualByComparingTo(expectedUsdSum);

        assertThat(rollupTotal).as("Rollup total parity for %s", group).isEqualTo(elideTotal);
        assertThat(rollupPriced).as("Rollup priced parity for %s", group).isEqualTo(elidePriced);
        assertThat(rollupSum).as("Rollup USD sum parity for %s", group).isEqualByComparingTo(elideSum);
    }

    private Team buildTeam(String name, String role, boolean allFlags) {
        Team team = new Team();
        team.setOrganization(org);
        team.setName(name);
        team.setRole(role);
        team.setManageState(allFlags);
        team.setManageCollection(allFlags);
        team.setManageJob(allFlags);
        team.setManageWorkspace(allFlags);
        team.setManageModule(allFlags);
        team.setManageProvider(allFlags);
        team.setManageVcs(allFlags);
        team.setManageTemplate(allFlags);
        team.setManagePolicies(allFlags);
        team.setPlanJob(allFlags);
        team.setApproveJob(allFlags);
        team.setDestroyJob(allFlags);
        return team;
    }

    private Workspace createWorkspace(String name, Project project, BigDecimal cost, String currency, boolean deleted) {
        Workspace ws = new Workspace();
        ws.setName(name);
        ws.setSource("empty");
        ws.setBranch("remote-content");
        ws.setTerraformVersion("1.9.0");
        ws.setOrganization(org);
        ws.setProject(project);
        ws.setDeleted(deleted);
        ws = workspaceRepository.saveAndFlush(ws);
        createdWorkspaceIds.add(ws.getId());
        if (cost != null) {
            workspaceCostWriter.writeCost(ws.getId(), cost, currency, new Date());
        }
        return ws;
    }
}
