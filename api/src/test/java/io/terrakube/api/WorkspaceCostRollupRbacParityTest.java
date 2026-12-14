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
    private String readFlagConflictGroup;
    private String customManageGroup;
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
        readFlagConflictGroup = "COST_READ_CONFLICT_" + suffix;
        customManageGroup = "COST_CUSTOM_MGR_" + suffix;

        org = new Organization();
        org.setName("cost-parity-org-" + suffix);
        org.setExecutionMode(io.terrakube.api.rs.ExecutionMode.remote);
        org = organizationRepository.saveAndFlush(org);

        Team adminTeam = teamRepository.saveAndFlush(buildTeam(adminGroup, "admin", true));
        createdTeamIds.add(adminTeam.getId());
        Team readerTeam = teamRepository.saveAndFlush(buildTeam(readerGroup, "read", false));
        createdTeamIds.add(readerTeam.getId());
        // Role "read" supersedes manageWorkspace=true -> must NOT see project workspaces
        Team readConflictTeam = teamRepository.saveAndFlush(buildTeam(readFlagConflictGroup, "read", true));
        createdTeamIds.add(readConflictTeam.getId());
        // Role "custom" with only manageWorkspace=true -> sees all org workspaces & project names
        Team customManageTeam = buildTeam(customManageGroup, "custom", false);
        customManageTeam.setManageWorkspace(true);
        customManageTeam = teamRepository.saveAndFlush(customManageTeam);
        createdTeamIds.add(customManageTeam.getId());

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
        // 5. Beta workspace without extra grants ($400.00 USD) and one EUR workspace (2000.00 EUR, lower pricedCount than USD)
        createWorkspace("ws-beta-private-" + suffix, beta, new BigDecimal("400.00"), "USD", false);
        createWorkspace("ws-beta-eur-" + suffix, beta, new BigDecimal("2000.00"), "EUR", false);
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
        // Superuser ("TERRAKUBE_ADMIN"): sees all 6 non-deleted workspaces ($760 USD, 2000 EUR; USD first by pricedCount=4 > 1)
        Response superResp = assertParityWithElide(List.of("TERRAKUBE_ADMIN"), 6, 5, new BigDecimal("760.00"), new BigDecimal("2000.00"));
        assertThat(superResp.jsonPath().getString("currencyTotals[0].currency")).isEqualTo("USD");
        assertThat(superResp.jsonPath().getString("currencyTotals[1].currency")).isEqualTo("EUR");
        assertThat(superResp.jsonPath().getList("projectTotals.projectName", String.class))
                .containsExactlyInAnyOrder(alpha.getName(), beta.getName(), "Unassigned");

        // Org admin (manageWorkspace = true): sees all 6 non-deleted workspaces ($760 USD + 2000 EUR)
        assertParityWithElide(List.of(adminGroup), 6, 5, new BigDecimal("760.00"), new BigDecimal("2000.00"));

        // Custom role with manageWorkspace=true: sees all 6 non-deleted workspaces and project names
        Response customResp = assertParityWithElide(List.of(customManageGroup), 6, 5, new BigDecimal("760.00"), new BigDecimal("2000.00"));
        assertThat(customResp.jsonPath().getList("projectTotals.projectName", String.class))
                .containsExactlyInAnyOrder(alpha.getName(), beta.getName(), "Unassigned");

        // Org read-only (manageWorkspace = false): sees only unassigned workspace ($10.00)
        assertParityWithElide(List.of(readerGroup), 1, 1, new BigDecimal("10.00"), null);

        // Role "read" supersedes manageWorkspace=true -> still sees only unassigned workspace ($10.00)
        assertParityWithElide(List.of(readFlagConflictGroup), 1, 1, new BigDecimal("10.00"), null);

        // ProjectAccess member on Alpha: sees 2 Alpha workspaces ($100.00) and real Alpha project name
        Response projResp = assertParityWithElide(List.of(projGroup), 2, 1, new BigDecimal("100.00"), null);
        assertThat(projResp.jsonPath().getString("projectTotals[0].projectName")).isEqualTo(alpha.getName());
        assertThat(projResp.jsonPath().getString("projectTotals[0].projectId")).isEqualTo(alpha.getId().toString());

        // Workspace Access member on Beta shared: sees 1 Beta workspace ($250.00), Beta name/id masked as "Other"/null
        Response wsResp = assertParityWithElide(List.of(wsGroup), 1, 1, new BigDecimal("250.00"), null);
        assertThat(wsResp.jsonPath().getString("projectTotals[0].projectName")).isEqualTo("Other");
        assertThat(wsResp.jsonPath().getString("projectTotals[0].projectId")).isNull();

        // Multi-group caller (projGroup + wsGroup): sees union (Alpha + Beta shared = $350.00), Alpha visible & Beta masked as "Other"
        Response multiGroupResp = assertParityWithElide(List.of(projGroup, wsGroup), 3, 2, new BigDecimal("350.00"), null);
        assertThat(multiGroupResp.jsonPath().getList("projectTotals.projectName", String.class))
                .containsExactlyInAnyOrder(alpha.getName(), "Other");

        // Outsider & missing org: indistinguishable 404 Not Found (no existence oracle)
        String outsiderPat = generatePAT(outsiderGroup);
        given()
                .header("Authorization", "Bearer " + outsiderPat)
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());
        given()
                .header("Authorization", "Bearer " + outsiderPat)
                .when()
                .get("/cost/v1/organization/" + UUID.randomUUID() + "/cost-summary")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());

        // Project-scoped filter: projGroup sees Alpha (200 OK, $100.00), 404 on Beta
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
                .statusCode(HttpStatus.NOT_FOUND.value());

        // Unassigned project filter (?projectId=__unassigned__): admin sees unassigned workspace ($10.00)
        String adminPat = generatePAT(adminGroup);
        Response unassignedSummary = given()
                .header("Authorization", "Bearer " + adminPat)
                .queryParam("projectId", "__unassigned__")
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary");
        unassignedSummary.then().statusCode(HttpStatus.OK.value());
        assertThat(unassignedSummary.jsonPath().getString("projectId")).isEqualTo("__unassigned__");
        assertThat(unassignedSummary.jsonPath().getInt("totalWorkspaces")).isEqualTo(1);
        assertThat(new BigDecimal(unassignedSummary.jsonPath().getString("currencyTotals[0].totalMonthlyCost")))
                .isEqualByComparingTo("10.00");
    }

    private Response assertParityWithElide(
            List<String> groups,
            int expectedTotal,
            int expectedPriced,
            BigDecimal expectedUsdSum,
            BigDecimal expectedEurSum) {
        String pat = generatePAT(groups.toArray(String[]::new));

        Response elideResp = given()
                .header("Authorization", "Bearer " + pat)
                .when()
                .get("/api/v1/organization/" + org.getId() + "/workspace");
        elideResp.then().statusCode(HttpStatus.OK.value());

        List<Map<String, Object>> elideWorkspaces = elideResp.jsonPath().getList("data");
        int elideTotal = elideWorkspaces.size();
        int elidePriced = 0;
        BigDecimal elideUsd = BigDecimal.ZERO;
        BigDecimal elideEur = BigDecimal.ZERO;
        for (Map<String, Object> item : elideWorkspaces) {
            @SuppressWarnings("unchecked")
            Map<String, Object> attrs = (Map<String, Object>) item.get("attributes");
            Object rawCost = attrs.get("currentMonthlyCost");
            Object rawCurrency = attrs.get("costCurrency");
            if (rawCost != null) {
                elidePriced++;
                BigDecimal amount = new BigDecimal(rawCost.toString());
                if ("EUR".equals(rawCurrency)) {
                    elideEur = elideEur.add(amount);
                } else {
                    elideUsd = elideUsd.add(amount);
                }
            }
        }

        Response costResp = given()
                .header("Authorization", "Bearer " + pat)
                .when()
                .get("/cost/v1/organization/" + org.getId() + "/cost-summary");
        costResp.then().statusCode(HttpStatus.OK.value());

        int rollupTotal = costResp.jsonPath().getInt("totalWorkspaces");
        int rollupPriced = costResp.jsonPath().getInt("pricedWorkspaces");
        List<Map<String, Object>> currencyTotals = costResp.jsonPath().getList("currencyTotals");
        BigDecimal rollupUsd = currencyTotals.stream()
                .filter(c -> "USD".equals(c.get("currency")))
                .map(c -> new BigDecimal(c.get("totalMonthlyCost").toString()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rollupEur = currencyTotals.stream()
                .filter(c -> "EUR".equals(c.get("currency")))
                .map(c -> new BigDecimal(c.get("totalMonthlyCost").toString()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertThat(elideTotal).as("Elide total for %s", groups).isEqualTo(expectedTotal);
        assertThat(elidePriced).as("Elide priced for %s", groups).isEqualTo(expectedPriced);
        assertThat(elideUsd).as("Elide USD sum for %s", groups).isEqualByComparingTo(expectedUsdSum);
        if (expectedEurSum != null) {
            assertThat(elideEur).as("Elide EUR sum for %s", groups).isEqualByComparingTo(expectedEurSum);
        }

        assertThat(rollupTotal).as("Rollup total parity for %s", groups).isEqualTo(elideTotal);
        assertThat(rollupPriced).as("Rollup priced parity for %s", groups).isEqualTo(elidePriced);
        assertThat(rollupUsd).as("Rollup USD sum parity for %s", groups).isEqualByComparingTo(elideUsd);
        assertThat(rollupEur).as("Rollup EUR sum parity for %s", groups).isEqualByComparingTo(elideEur);
        return costResp;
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
