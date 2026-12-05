package io.terrakube.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.workspace.Workspace;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;

public class ProjectTests extends ServerApplicationTests {

    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private io.terrakube.api.repository.PolicySetRepository policySetRepository;

    @Autowired
    private io.terrakube.api.repository.PolicyAttachmentRepository policyAttachmentRepository;

    @Autowired
    private io.terrakube.api.repository.PolicyExemptionRepository policyExemptionRepository;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void createHistoryAsOrgMember() {
        String projectId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),"Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"project\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"test-project\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/project")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),"Content-Type", "application/vnd.api+json")
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/project/" + projectId )
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/project/"+projectId)
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void createHistoryAsOrgMemberCli() {
        String projectId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),"Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"project\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"test-sample\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/remote/tfe/v2/organizations/simple/projects")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),"Content-Type", "application/vnd.api+json")
                .when()
                .get("/remote/tfe/v2/organizations/simple/projects")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        // Delete only the project created by this test. Using deleteAll() would also remove seeded
        // fixture projects that have workspace FK references, causing a referential integrity violation.
        projectRepository.deleteById(java.util.UUID.fromString(projectId));
    }




    @Test
    void duplicateProjectNameIsRejectedWithConflict() {
        String id = createProject("duplicate-name-check", HttpStatus.CREATED.value());
        try {
            createProject("duplicate-name-check", HttpStatus.CONFLICT.value());
        } finally {
            deleteProject(id);
        }
    }

    @Test
    void oversizedAndBlankProjectNamesAreRejectedAsBadRequests() {
        createProject("x".repeat(257), HttpStatus.BAD_REQUEST.value());
        createProject("   ", HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void projectNameAtTheLimitIsAccepted() {
        deleteProject(createProject("y".repeat(256), HttpStatus.CREATED.value()));
    }

    @Test
    void projectWithWorkspacesCannotBeDeleted() {
        String projectId = createProject("delete-guard-check", HttpStatus.CREATED.value());
        String workspaceName = "delete-guard-" + UUID.randomUUID();
        try {
            Workspace workspace = new Workspace();
            workspace.setName(workspaceName);
            workspace.setSource("empty");
            workspace.setBranch("remote-content");
            workspace.setTerraformVersion("1.14.0");
            workspace.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
            workspace.setProject(projectRepository.findById(UUID.fromString(projectId)).orElseThrow());
            workspaceRepository.save(workspace);

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                    .when()
                    .delete("/api/v1/organization/" + ORG + "/project/" + projectId)
                    .then()
                    .statusCode(HttpStatus.CONFLICT.value())
                    .body(containsString("still has 1 workspace"));
        } finally {
            jdbcTemplate.update("delete from workspace where name = ?", workspaceName);
            deleteProject(projectId);
        }
    }

    @Test
    void aSoftDeletedWorkspaceDoesNotBlockTheDeleteAndIsLetGo() {
        String projectId = createProject("delete-soft-deleted-check", HttpStatus.CREATED.value());
        String workspaceName = "delete-soft-" + UUID.randomUUID();
        try {
            Workspace workspace = new Workspace();
            workspace.setName(workspaceName);
            workspace.setSource("empty");
            workspace.setBranch("remote-content");
            workspace.setTerraformVersion("1.14.0");
            workspace.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
            workspace.setProject(projectRepository.findById(UUID.fromString(projectId)).orElseThrow());
            workspace.setDeleted(true);
            workspaceRepository.save(workspace);

            deleteProject(projectId);

            Integer stillPointing = jdbcTemplate.queryForObject(
                    "select count(*) from workspace where name = ? and project_id is not null", Integer.class, workspaceName);
            assertEquals(0, stillPointing);
        } finally {
            jdbcTemplate.update("delete from workspace where name = ?", workspaceName);
            jdbcTemplate.update("delete from project where id = ?", projectId);
        }
    }

    @Test
    void projectWithAPolicyAttachmentCannotBeDeletedAndTheMessageSaysWhy() {
        String projectId = createProject("delete-guard-policy", HttpStatus.CREATED.value());
        io.terrakube.api.rs.policy.PolicySet policySet = new io.terrakube.api.rs.policy.PolicySet();
        policySet.setName("guard-" + UUID.randomUUID());
        policySet.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        policySet = policySetRepository.save(policySet);
        io.terrakube.api.rs.policy.PolicyAttachment attachment = new io.terrakube.api.rs.policy.PolicyAttachment();
        attachment.setPolicySet(policySet);
        attachment.setProject(projectRepository.findById(UUID.fromString(projectId)).orElseThrow());
        attachment = policyAttachmentRepository.save(attachment);
        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                    .when()
                    .delete("/api/v1/organization/" + ORG + "/project/" + projectId)
                    .then()
                    .statusCode(HttpStatus.CONFLICT.value())
                    .body(org.hamcrest.Matchers.containsString("1 policy attachment"));
        } finally {
            jdbcTemplate.update("delete from policy_attachment where id = ?", attachment.getId().toString());
            jdbcTemplate.update("delete from policy_set where id = ?", policySet.getId().toString());
            deleteProject(projectId);
        }
    }

    @Test
    void projectWithOnlyAPolicyExemptionCannotBeDeletedAndTheMessageNamesJustThat() {
        String projectId = createProject("delete-guard-exemption", HttpStatus.CREATED.value());
        io.terrakube.api.rs.Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        io.terrakube.api.rs.policy.PolicySet policySet = new io.terrakube.api.rs.policy.PolicySet();
        policySet.setName("guard-ex-" + UUID.randomUUID());
        policySet.setOrganization(organization);
        policySet = policySetRepository.save(policySet);
        io.terrakube.api.rs.policy.PolicyExemption exemption = new io.terrakube.api.rs.policy.PolicyExemption();
        exemption.setPolicySet(policySet);
        exemption.setOrganization(organization);
        exemption.setRuleId("rule-1");
        exemption.setTicketReference("TICKET-1");
        exemption.setJustification("test");
        exemption.setProject(projectRepository.findById(UUID.fromString(projectId)).orElseThrow());
        exemption = policyExemptionRepository.save(exemption);
        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                    .when()
                    .delete("/api/v1/organization/" + ORG + "/project/" + projectId)
                    .then()
                    .statusCode(HttpStatus.CONFLICT.value())
                    .body(org.hamcrest.Matchers.containsString("1 policy exemption"))
                    .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("0 policy")));
        } finally {
            jdbcTemplate.update("delete from policy_exemption where id = ?", exemption.getId().toString());
            jdbcTemplate.update("delete from policy_set where id = ?", policySet.getId().toString());
            deleteProject(projectId);
        }
    }

    @Test
    void landingTabOverrideIsAcceptedAndUnknownTabsAreRejected() {
        String id = createProject("landing-tab-check", HttpStatus.CREATED.value());
        try {
            patchLandingTab(id, "workspaces", HttpStatus.NO_CONTENT.value());
            patchLandingTab(id, "nonsense", HttpStatus.BAD_REQUEST.value());
        } finally {
            deleteProject(id);
        }
    }

    @Test
    void theOrganizationLandingTabOnlyAcceptsKnownTabs() {
        try {
            patchOrganizationLandingTab("\"teams\"", HttpStatus.NO_CONTENT.value());
            patchOrganizationLandingTab("\"nonsense\"", HttpStatus.BAD_REQUEST.value());
            patchOrganizationLandingTab("\"\"", HttpStatus.BAD_REQUEST.value());
        } finally {
            patchOrganizationLandingTab("null", HttpStatus.NO_CONTENT.value());
        }
    }

    private void patchOrganizationLandingTab(String value, int expectedStatus) {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"organization\",\"id\":\"" + ORG + "\",\"attributes\":{\"projectLandingTab\":" + value + "}}}")
                .when()
                .patch("/api/v1/organization/" + ORG)
                .then()
                .statusCode(expectedStatus);
    }

    private void patchLandingTab(String id, String tab, int expectedStatus) {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + id + "\",\"attributes\":{\"landingTab\":\"" + tab + "\"}}}")
                .when()
                .patch("/api/v1/organization/" + ORG + "/project/" + id)
                .then()
                .statusCode(expectedStatus);
    }

    private String createProject(String name, int expectedStatus) {
        return given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"attributes\":{\"name\":\"" + name + "\"}}}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/project")
                .then()
                .statusCode(expectedStatus)
                .extract()
                .path("data.id");
    }

    private void deleteProject(String id) {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/project/" + id)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void invalidProjectNamesAreRejectedWithBadRequestAndSpacesAreAllowed() {
        for (String invalidName : new String[] {"core:prod", "core#prod", " leading", "trailing ", "x".repeat(257)}) {
            createProject(invalidName, HttpStatus.BAD_REQUEST.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"projects\",\"attributes\":{\"name\":\"" + invalidName + "\"}}}")
                    .when()
                    .post("/remote/tfe/v2/organizations/simple/projects")
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        }

        String elideId = createProject("Platform Core", HttpStatus.CREATED.value());
        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"project\",\"id\":\"" + elideId + "\",\"attributes\":{\"name\":\"bad:rename\"}}}")
                    .when()
                    .patch("/api/v1/organization/" + ORG + "/project/" + elideId)
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        } finally {
            deleteProject(elideId);
        }

        String tfeId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"projects\",\"attributes\":{\"name\":\"Cloud Ops\"}}}")
                .when()
                .post("/remote/tfe/v2/organizations/simple/projects")
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .extract()
                .path("data.id");
        projectRepository.deleteById(UUID.fromString(tfeId));
    }

    @Test
    void legacyProjectNameRemainsEditableForOtherFields() {
        var organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        io.terrakube.api.rs.project.Project legacy = new io.terrakube.api.rs.project.Project();
        legacy.setName("legacy.project");
        legacy.setOrganization(organization);
        legacy = projectRepository.save(legacy);

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"project\",\"id\":\"" + legacy.getId()
                            + "\",\"attributes\":{\"description\":\"Updated legacy project\"}}}")
                    .when()
                    .patch("/api/v1/organization/" + ORG + "/project/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"project\",\"id\":\"" + legacy.getId()
                            + "\",\"attributes\":{\"name\":\"bad:x\"}}}")
                    .when()
                    .patch("/api/v1/organization/" + ORG + "/project/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        } finally {
            projectRepository.deleteById(legacy.getId());
        }
    }
}
