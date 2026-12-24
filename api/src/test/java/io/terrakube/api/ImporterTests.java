package io.terrakube.api;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class ImporterTests extends ServerApplicationTests {

    @Test
    void forbiddenGetImporterWorkspaces() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .header("X-TFC-Url", "https://fake.com")
                .header("X-TFC-Token", "12345")
                .header("Content-Type", "application/json")
                .queryParam("organization", "my-org")
                .when()
                .get("/importer/tfcloud/workspaces")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void forbiddenGetImporterWorkspaceVarsets() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .header("X-TFC-Url", "https://fake.com")
                .header("X-TFC-Token", "12345")
                .header("Content-Type", "application/json")
                .when()
                .get("/importer/tfcloud/workspaces/ws-123/varsets")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void forbiddenPostImporterWorkspaces() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .header("X-TFC-Url", "https://fake.com")
                .header("X-TFC-Token", "12345")
                .header("Content-Type", "application/json")
                .body("{}")
                .when()
                .post("/importer/tfcloud/workspaces")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void forbiddenCrossOrganizationWorkspaceCreationAndVcsBinding() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Organization orgA = null;
        Organization orgB = null;
        Team lowPrivTeamA = null;
        Team managerTeamA = null;
        Vcs vcsB = null;

        try {
            orgA = new Organization();
            orgA.setName("importer-org-a-" + suffix);
            orgA.setDescription("Org A for GHSA-685g-657g-8g2w test");
            orgA = organizationRepository.saveAndFlush(orgA);

            orgB = new Organization();
            orgB.setName("importer-org-b-" + suffix);
            orgB.setDescription("Org B for GHSA-685g-657g-8g2w test");
            orgB = organizationRepository.saveAndFlush(orgB);

            String lowPrivGroup = "LOW_PRIV_ORG_A_" + suffix;
            lowPrivTeamA = buildTeam(orgA, lowPrivGroup, "custom", false);
            lowPrivTeamA = teamRepository.saveAndFlush(lowPrivTeamA);

            String managerGroup = "MANAGER_ORG_A_" + suffix;
            managerTeamA = buildTeam(orgA, managerGroup, "write", true);
            managerTeamA.setManageModule(false);
            managerTeamA.setManageProvider(false);
            managerTeamA.setManageVcs(false);
            managerTeamA.setManageTemplate(false);
            managerTeamA.setManagePolicies(false);
            managerTeamA.setManageCollection(false);
            managerTeamA = teamRepository.saveAndFlush(managerTeamA);

            vcsB = new Vcs();
            vcsB.setName("vcs-org-b-" + suffix);
            vcsB.setDescription("Org B VCS");
            vcsB.setVcsType(VcsType.GITHUB);
            vcsB.setClientId("client-id");
            vcsB.setClientSecret("client-secret");
            vcsB.setOrganization(orgB);
            vcsB = vcsRepository.saveAndFlush(vcsB);

            String lowPrivPat = generatePAT(lowPrivGroup);
            String managerPat = generatePAT(managerGroup);

            // Control: low-privilege Org A PAT cannot read Org B's VCS via Elide
            given()
                    .headers("Authorization", "Bearer " + lowPrivPat)
                    .when()
                    .get("/api/v1/organization/" + orgB.getId() + "/vcs/" + vcsB.getId())
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            // PoC 1: low-privilege Org A PAT cannot create a workspace in Org B
            given()
                    .headers("Authorization", "Bearer " + lowPrivPat)
                    .header("X-TFC-Url", "https://app.terraform.io")
                    .header("X-TFC-Token", "dummy")
                    .header("Content-Type", "application/json")
                    .body("{\"organizationId\":\"" + orgB.getId() + "\",\"name\":\"poc\",\"terraformVersion\":\"1.9.5\"}")
                    .when()
                    .post("/importer/tfcloud/workspaces")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            assertFalse(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(orgB.getId(), "poc"));

            // Low-privilege Org A PAT also cannot create a workspace in its own Org A
            given()
                    .headers("Authorization", "Bearer " + lowPrivPat)
                    .header("X-TFC-Url", "https://app.terraform.io")
                    .header("X-TFC-Token", "dummy")
                    .header("Content-Type", "application/json")
                    .body("{\"organizationId\":\"" + orgA.getId() + "\",\"name\":\"poc-self\",\"terraformVersion\":\"1.9.5\"}")
                    .when()
                    .post("/importer/tfcloud/workspaces")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            assertFalse(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(orgA.getId(), "poc-self"));

            // PoC 2: low-privilege Org A PAT cannot bind Org B's VCS into Org A
            given()
                    .headers("Authorization", "Bearer " + lowPrivPat)
                    .header("X-TFC-Url", "https://app.terraform.io")
                    .header("X-TFC-Token", "dummy")
                    .header("Content-Type", "application/json")
                    .body("{\"organizationId\":\"" + orgA.getId() + "\",\"vcsId\":\"" + vcsB.getId() + "\",\"name\":\"poc-vcs\",\"terraformVersion\":\"1.9.5\"}")
                    .when()
                    .post("/importer/tfcloud/workspaces")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            assertFalse(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(orgA.getId(), "poc-vcs"));

            // Even a workspace manager in Org A cannot bind Org B's VCS into Org A
            given()
                    .headers("Authorization", "Bearer " + managerPat)
                    .header("X-TFC-Url", "https://app.terraform.io")
                    .header("X-TFC-Token", "dummy")
                    .header("Content-Type", "application/json")
                    .body("{\"organizationId\":\"" + orgA.getId() + "\",\"vcsId\":\"" + vcsB.getId() + "\",\"name\":\"poc-vcs-mgr\",\"terraformVersion\":\"1.9.5\"}")
                    .when()
                    .post("/importer/tfcloud/workspaces")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            assertFalse(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(orgA.getId(), "poc-vcs-mgr"));
        } finally {
            if (vcsB != null) {
                vcsRepository.delete(vcsB);
            }
            if (lowPrivTeamA != null) {
                teamRepository.delete(lowPrivTeamA);
            }
            if (managerTeamA != null) {
                teamRepository.delete(managerTeamA);
            }
            if (orgA != null) {
                organizationRepository.delete(orgA);
            }
            if (orgB != null) {
                organizationRepository.delete(orgB);
            }
        }
    }

    @Test
    void authorizedManagerPassesImportAuthorizationGuard() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Organization orgA = null;
        Team managerTeamA = null;
        Vcs vcsA = null;

        try {
            orgA = new Organization();
            orgA.setName("importer-ok-a-" + suffix);
            orgA.setDescription("Org A positive-path import guard test");
            orgA = organizationRepository.saveAndFlush(orgA);

            String managerGroup = "MANAGER_OK_ORG_A_" + suffix;
            managerTeamA = buildTeam(orgA, managerGroup, "write", true);
            managerTeamA.setManageModule(false);
            managerTeamA.setManageProvider(false);
            managerTeamA.setManageVcs(false);
            managerTeamA.setManageTemplate(false);
            managerTeamA.setManagePolicies(false);
            managerTeamA.setManageCollection(false);
            managerTeamA = teamRepository.saveAndFlush(managerTeamA);

            vcsA = new Vcs();
            vcsA.setName("vcs-ok-a-" + suffix);
            vcsA.setDescription("Org A VCS");
            vcsA.setVcsType(VcsType.GITHUB);
            vcsA.setClientId("client-id");
            vcsA.setClientSecret("client-secret");
            vcsA.setOrganization(orgA);
            vcsA = vcsRepository.saveAndFlush(vcsA);

            String managerPat = generatePAT(managerGroup);

            // An authorized org workspace manager with a same-org VCS passes @PreAuthorize (verifying
            // SpEL #request binding) and reaches WorkspaceService.importWorkspace. Using an invalid
            // workspace name fails fast inside importWorkspace without outbound calls to app.terraform.io.
            given()
                    .headers("Authorization", "Bearer " + managerPat)
                    .header("X-TFC-Url", "https://app.terraform.io")
                    .header("X-TFC-Token", "dummy")
                    .header("Content-Type", "application/json")
                    .body("{\"organizationId\":\"" + orgA.getId() + "\",\"vcsId\":\"" + vcsA.getId() + "\",\"name\":\"invalid:name\",\"terraformVersion\":\"1.9.5\"}")
                    .when()
                    .post("/importer/tfcloud/workspaces")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.OK.value())
                    .body(containsString("There was an error creating the workspace:"));

            assertFalse(workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(orgA.getId(), "invalid:name"));
        } finally {
            if (vcsA != null) {
                vcsRepository.delete(vcsA);
            }
            if (managerTeamA != null) {
                teamRepository.delete(managerTeamA);
            }
            if (orgA != null) {
                organizationRepository.delete(orgA);
            }
        }
    }

    private Team buildTeam(Organization organization, String name, String role, boolean allFlags) {
        Team team = new Team();
        team.setOrganization(organization);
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
}
