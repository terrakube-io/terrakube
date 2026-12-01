package io.terrakube.api;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

class OrganizationExecutionSettingsTests extends ServerApplicationTests {
    private static final UUID ORGANIZATION_ID = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
    private Team team;
    private Agent agent;
    private Project project;
    private Workspace workspace;

    @AfterEach
    void cleanUp() {
        if (team != null) {
            teamRepository.deleteById(team.getId());
        }
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        organization.setExecutionMode(ExecutionMode.remote);
        organization.setDefaultAgent(null);
        organizationRepository.save(organization);
        if (workspace != null) {
            workspaceRepository.deleteById(workspace.getId());
        }
        if (project != null) {
            projectRepository.deleteById(project.getId());
        }
        if (agent != null) {
            agentRepository.deleteById(agent.getId());
        }
    }

    @Test
    void crossOrganizationAgentIsRejected() {
        Organization other = organizationRepository.findById(UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a"))
                .orElseThrow();
        agent = new Agent();
        agent.setName("other-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(other);
        agent = agentRepository.save(agent);

        assertThat(patchAgent(generatePAT("TERRAKUBE_ADMIN"), agent)).isEqualTo(400);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent()).isNull();
    }

    @Test
    void defaultAgentCannotBeDeletedUntilItIsUnassigned() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("default-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        String token = generatePAT("TERRAKUBE_ADMIN");
        assertThat(patchAgent(token, agent)).isEqualTo(204);

        int status = given().headers("Authorization", "Bearer " + token)
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/agent/" + agent.getId())
                .then().extract().statusCode();
        assertThat(status).isEqualTo(409);
        assertThat(agentRepository.findById(agent.getId())).isPresent();
    }

    @Test
    void projectDefaultAgentCannotBeDeletedUntilItIsUnassigned() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("project-default-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        project = new Project();
        project.setName("agent-default-project");
        project.setOrganization(organization);
        project.setDefaultAgent(agent);
        project = projectRepository.save(project);

        int status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/agent/" + agent.getId())
                .then().extract().statusCode();
        assertThat(status).isEqualTo(409);
        assertThat(agentRepository.findById(agent.getId())).isPresent();
    }

    @Test
    void projectWithWorkspaceCannotMoveThroughApi() {
        Organization source = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        Organization target = organizationRepository.findById(UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a"))
                .orElseThrow();
        project = new Project();
        project.setName("project-move-test");
        project.setOrganization(source);
        project = projectRepository.save(project);
        workspace = new Workspace();
        workspace.setName("project-move-test");
        workspace.setOrganization(source);
        workspace.setProject(project);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);

        int status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "GCP_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId()
                        + "\",\"relationships\":{\"organization\":{\"data\":{\"type\":\"organization\",\"id\":\""
                        + target.getId() + "\"}}}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/project/" + project.getId())
                .then().extract().statusCode();
        assertThat(status).isEqualTo(409);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(ORGANIZATION_ID);
    }

    @Test
    void organizationAdminCanChangeExecutionModeButNotOtherSettings() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        team = new Team();
        team.setName("EXECUTION_ORG_ADMIN");
        team.setOrganization(organization);
        team.setRole("admin");
        team.setManageState(true);
        team.setManageCollection(true);
        team.setManageJob(true);
        team.setManageWorkspace(true);
        team.setManageModule(true);
        team.setManageProvider(true);
        team.setManageVcs(true);
        team.setManageTemplate(true);
        team.setManagePolicies(true);
        team.setPlanJob(true);
        team.setApproveJob(true);
        team.setDestroyJob(true);
        team = teamRepository.save(team);
        String token = generatePAT("EXECUTION_ORG_ADMIN");

        assertThat(patch(token, "{\"executionMode\":\"local\"}")).isEqualTo(204);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getExecutionMode())
                .isEqualTo(ExecutionMode.local);
        assertThat(patch(token, "{\"description\":\"not permitted\"}")).isEqualTo(403);
        assertThat(patch(generatePAT("AZURE_DEVELOPERS"), "{\"executionMode\":\"remote\"}")).isEqualTo(403);
        agent = new Agent();
        agent.setName("org-admin-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        assertThat(patchAgent(token, agent)).isEqualTo(204);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent().getId())
                .isEqualTo(agent.getId());
    }

    private int patch(String token, String attributes) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"organization\",\"id\":\"" + ORGANIZATION_ID
                        + "\",\"attributes\":" + attributes + "}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID).then().extract().statusCode();
    }

    private int patchAgent(String token, Agent selectedAgent) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"organization\",\"id\":\"" + ORGANIZATION_ID
                        + "\",\"relationships\":{\"defaultAgent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                        + selectedAgent.getId() + "\"}}}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID).then().extract().statusCode();
    }
}
