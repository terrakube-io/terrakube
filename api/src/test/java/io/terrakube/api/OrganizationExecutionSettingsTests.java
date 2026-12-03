package io.terrakube.api;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.AgentUrlValidator;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.PersistentExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

class OrganizationExecutionSettingsTests extends ServerApplicationTests {
    private static final UUID ORGANIZATION_ID = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
    @Autowired
    private JdbcTemplate jdbc;
    private Team team;
    private Agent agent;
    private Agent projectAgent;
    private Project project;
    private Workspace workspace;
    private Job job;
    private Project secondProject;

    @AfterEach
    void cleanUp() {
        if (job != null) {
            jobRepository.deleteById(job.getId());
        }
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
        if (secondProject != null) {
            projectRepository.deleteById(secondProject.getId());
        }
        if (agent != null) {
            agentRepository.deleteById(agent.getId());
        }
        if (projectAgent != null) {
            agentRepository.deleteById(projectAgent.getId());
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
    void workspaceAgentCannotBeDeletedUntilItIsUnassigned() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("workspace-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        workspace = new Workspace();
        workspace.setName("workspace-agent-reference");
        workspace.setOrganization(organization);
        workspace.setAgent(agent);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);

        int status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                .delete("/api/v1/organization/" + ORGANIZATION_ID + "/agent/" + agent.getId())
                .then().extract().statusCode();
        assertThat(status).isEqualTo(409);
        assertThat(agentRepository.findById(agent.getId())).isPresent();
        jdbc.update("update workspace set deleted = true where id = ?", workspace.getId().toString());
        try {
            status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                    .delete("/api/v1/organization/" + ORGANIZATION_ID + "/agent/" + agent.getId())
                    .then().extract().statusCode();
            assertThat(status).isEqualTo(409);
        } finally {
            jdbc.update("update workspace set deleted = false where id = ?", workspace.getId().toString());
        }
    }

    @Test
    void workspaceUpdatesOnlyRejectEffectiveModeChangesWithActiveRuns() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        project = new Project();
        project.setName("same-mode-first");
        project.setOrganization(organization);
        project = projectRepository.save(project);
        secondProject = new Project();
        secondProject.setName("same-mode-second");
        secondProject.setOrganization(organization);
        secondProject = projectRepository.save(secondProject);
        workspace = new Workspace();
        workspace.setName("mode-noop");
        workspace.setOrganization(organization);
        workspace.setProject(project);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
        job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.pending);
        job = jobRepository.save(job);
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        String path = "/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId();

        assertThat(patchWorkspace(token, path,
                "\"attributes\":{\"inheritExecutionMode\":true,\"executionMode\":\"local\"}")).isEqualTo(204);
        assertThat(patchWorkspace(token, path,
                "\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                        + secondProject.getId() + "\"}}}")).isEqualTo(204);
        assertThat(patchWorkspace(token, path,
                "\"attributes\":{\"inheritExecutionMode\":false,\"executionMode\":\"remote\"}")).isEqualTo(204);
        assertThat(patchWorkspace(token, path,
                "\"attributes\":{\"inheritExecutionMode\":true,\"executionMode\":\"local\"}")).isEqualTo(204);
        assertThat(patchWorkspace(token, path, "\"attributes\":{\"inheritExecutionMode\":false}")).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getEffectiveExecutionMode())
                .isEqualTo(ExecutionMode.remote);
    }

    @Test
    void organizationNoOpModeChangeDoesNotRejectActiveInheritedRuns() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        organization.setExecutionMode(null);
        organization = organizationRepository.save(organization);
        workspace = new Workspace();
        workspace.setName("organization-mode-noop");
        workspace.setOrganization(organization);
        workspace.setInheritExecutionMode(true);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
        job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.pending);
        job = jobRepository.save(job);

        assertThat(patch(generatePAT("TERRAKUBE_ADMIN"), "{\"executionMode\":\"remote\"}")).isEqualTo(204);
        assertThat(patch(generatePAT("TERRAKUBE_ADMIN"), "{\"executionMode\":\"local\"}")).isEqualTo(409);
    }

    @Test
    void atomicProjectAndWorkspaceChangesGuardTheEffectiveMode() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        project = new Project();
        project.setName("atomic-mode-project");
        project.setOrganization(organization);
        project = projectRepository.save(project);
        workspace = new Workspace();
        workspace.setName("atomic-mode-workspace");
        workspace.setOrganization(organization);
        workspace.setProject(project);
        workspace.setInheritExecutionMode(true);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
        job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.pending);
        job = jobRepository.save(job);

        String workspaceUpdate = """
                {"op":"update","href":"/organization/%s/workspace/%s",
                 "data":{"type":"workspace","id":"%s","attributes":{"inheritExecutionMode":false}}}
                """.formatted(ORGANIZATION_ID, workspace.getId(), workspace.getId());
        String projectUpdate = """
                {"op":"update","href":"/organization/%s/project/%s",
                 "data":{"type":"project","id":"%s","attributes":{"defaultExecutionMode":"local"}}}
                """.formatted(ORGANIZATION_ID, project.getId(), project.getId());
        String atomic = "application/vnd.api+json; ext=\"https://jsonapi.org/ext/atomic\"";
        int status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", atomic, "Accept", atomic)
                .body("{\"atomic:operations\":[" + workspaceUpdate + "," + projectUpdate + "]}")
                .post("/api/v1/operations").then().extract().statusCode();
        assertThat(status).isIn(200, 204);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getEffectiveExecutionMode())
                .isEqualTo(ExecutionMode.remote);
    }

    private int patchWorkspace(String token, String path, String fields) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + workspace.getId() + "\"," + fields + "}}")
                .patch(path).then().extract().statusCode();
    }

    @Test
    void detachedWorkspaceRoutesToProjectAndOrganizationDefaultAgents() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("detached-routing-agent");
        agent.setUrl("http://127.0.0.1:8090");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        organization.setDefaultAgent(agent);
        organizationRepository.save(organization);
        projectAgent = new Agent();
        projectAgent.setName("detached-routing-project-agent");
        projectAgent.setUrl("http://127.0.0.2:8090");
        projectAgent.setOrganization(organization);
        projectAgent = agentRepository.save(projectAgent);

        project = new Project();
        project.setName("detached-routing-project");
        project.setOrganization(organization);
        project.setInheritAgent(false);
        project.setDefaultAgent(projectAgent);
        project = projectRepository.save(project);
        workspace = new Workspace();
        workspace.setName("detached-routing-workspace");
        workspace.setOrganization(organization);
        workspace.setProject(project);
        workspace.setInheritAgent(true);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.14.0");
        workspace = workspaceRepository.save(workspace);

        PersistentExecutorService executor = new PersistentExecutorService("http://default", null, null, "unused");
        executor.setAgentUrlValidator(new AgentUrlValidator(false));
        Job job = new Job();
        job.setWorkspace(workspaceRepository.findById(workspace.getId()).orElseThrow());
        assertThat((String) ReflectionTestUtils.invokeMethod(executor, "getExecutorUrl", job))
                .isEqualTo("http://127.0.0.2:8090/api/v1/terraform-rs");

        project.setInheritAgent(true);
        projectRepository.save(project);
        job.setWorkspace(workspaceRepository.findById(workspace.getId()).orElseThrow());
        assertThat((String) ReflectionTestUtils.invokeMethod(executor, "getExecutorUrl", job))
                .isEqualTo("http://127.0.0.1:8090/api/v1/terraform-rs");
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
