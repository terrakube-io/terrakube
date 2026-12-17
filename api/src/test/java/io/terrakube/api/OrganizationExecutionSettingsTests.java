package io.terrakube.api;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.PersistentResource;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.workspace.WorkspaceExecutionModeHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.AgentUrlValidator;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.PersistentExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OrganizationExecutionSettingsTests extends ServerApplicationTests {
    private static final UUID ORGANIZATION_ID = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private WorkspaceExecutionModeHook workspaceExecutionModeHook;
    @Autowired
    private ExecutionModeGuard executionModeGuard;
    @Autowired
    private WorkspaceProjectAssignmentWriter assignmentWriter;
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
    void organizationAgentCannotChangeWhileAnInheritedWorkspaceRunIsActive() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("active-org-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);

        workspace = createActiveWorkspace(organization, null, true);
        job = createActiveJob(organization, workspace);
        job.setStatus(JobStatus.waitingApproval);
        job = jobRepository.save(job);
        team = createExecutionAdmin(organization);

        assertThat(patchAgent(generatePAT(team.getName()), agent)).isEqualTo(409);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent()).isNull();
    }

    @Test
    void projectAgentCannotChangeWhileAnInheritedWorkspaceRunIsActive() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        projectAgent = new Agent();
        projectAgent.setName("active-project-agent");
        projectAgent.setUrl("http://example.test");
        projectAgent.setOrganization(organization);
        projectAgent = agentRepository.save(projectAgent);

        project = new Project();
        project.setName("active-project-agent-guard");
        project.setOrganization(organization);
        project.setInheritAgent(false);
        project = projectRepository.save(project);
        workspace = createActiveWorkspace(organization, project, true);
        job = createActiveJob(organization, workspace);
        team = createExecutionAdmin(organization);

        assertThat(patchProjectAgent(generatePAT(team.getName()), projectAgent)).isEqualTo(409);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getDefaultAgent()).isNull();
    }

    @Test
    void projectAgentInheritanceCannotChangeWhileAnInheritedWorkspaceRunIsActive() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        project = new Project();
        project.setName("active-project-agent-inheritance-guard");
        project.setOrganization(organization);
        project = projectRepository.save(project);
        workspace = createActiveWorkspace(organization, project, true);
        job = createActiveJob(organization, workspace);
        team = createExecutionAdmin(organization);

        assertThat(patchProjectInheritance(generatePAT(team.getName()), false)).isEqualTo(409);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().isInheritAgent()).isTrue();
    }

    @Test
    void workspaceAgentCannotChangeWhileAWorkspaceRunIsActive() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("active-workspace-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);

        workspace = createActiveWorkspace(organization, null, false);
        job = createActiveJob(organization, workspace);
        team = createExecutionAdmin(organization);

        assertThat(patchWorkspaceAgent(generatePAT(team.getName()), workspace, agent)).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getAgent()).isNull();
    }

    @Test
    void workspaceAgentInheritanceCannotChangeWhileARunIsActive() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = createActiveWorkspace(organization, null, true);
        job = createActiveJob(organization, workspace);
        team = createExecutionAdmin(organization);

        assertThat(patchWorkspaceInheritance(generatePAT(team.getName()), workspace, false)).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isInheritAgent()).isTrue();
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
    void inheritedPoolChangesAreBlockedOnProjectMovesDuringAnActiveRun() {
        setupProjectPoolMove();
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        String path = "/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId();
        String target = "\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                + secondProject.getId() + "\"}}}";

        assertThat(patchWorkspace(token, path, target)).isEqualTo(409);
        assertThat(patchWorkspace(token, path, "\"relationships\":{\"project\":{\"data\":null}}")).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                .isEqualTo(project.getId());

        job.setStatus(JobStatus.completed);
        jobRepository.saveAndFlush(job);
        assertThat(patchWorkspace(token, path, target)).isEqualTo(204);
    }

    @Test
    void projectMovesWithUnchangedOrExplicitPoolAreAllowedDuringAnActiveRun() {
        setupProjectPoolMove();
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        String path = "/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId();
        String target = "\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                + secondProject.getId() + "\"}}}";

        secondProject.setInheritAgent(false);
        secondProject.setDefaultAgent(projectAgent);
        secondProject = projectRepository.saveAndFlush(secondProject);
        assertThat(patchWorkspace(token, path, target)).isEqualTo(204);

        secondProject.setInheritAgent(true);
        secondProject = projectRepository.saveAndFlush(secondProject);
        workspace = workspaceRepository.findById(workspace.getId()).orElseThrow();
        workspace.setInheritAgent(false);
        workspace.setAgent(projectAgent);
        workspaceRepository.saveAndFlush(workspace);
        assertThat(patchWorkspace(token, path, "\"relationships\":{\"project\":{\"data\":null}}")).isEqualTo(204);
    }

    @Test
    void scheduledProjectAssignmentGuardsTheEffectivePool() {
        setupProjectPoolMove();
        assertThatThrownBy(() -> assignmentWriter.assign(workspace.getId(), secondProject))
                .isInstanceOf(WorkspaceManagementException.class)
                .hasMessageContaining("Agent pool");
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                .isEqualTo(project.getId());
        job.setStatus(JobStatus.completed);
        jobRepository.saveAndFlush(job);
        assignmentWriter.assign(workspace.getId(), secondProject);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                .isEqualTo(secondProject.getId());
    }

    @Test
    void deferredAssignmentPreservesManualReassignmentAndStopsWhenDefaultChanges() {
        setupProjectPoolMove();
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        String originalDefault = organization.getDefault_project_id();
        organization.setDefault_project_id(secondProject.getId().toString());
        organizationRepository.saveAndFlush(organization);
        try {
            assertThatThrownBy(() -> assignmentWriter.assignIfUnchanged(
                    workspace.getId(), organization, secondProject, project.getId()))
                    .isInstanceOf(WorkspaceManagementException.class);
            job.setStatus(JobStatus.completed);
            jobRepository.saveAndFlush(job);
            workspace.setProject(project);
            workspace = workspaceRepository.saveAndFlush(workspace);
            assertThat(assignmentWriter.assignIfUnchanged(
                    workspace.getId(), organization, secondProject, null)).isFalse();
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                    .isEqualTo(project.getId());

            workspace.setProject(null);
            workspace = workspaceRepository.saveAndFlush(workspace);
            assertThat(assignmentWriter.assignIfUnchanged(
                    workspace.getId(), organization, secondProject, project.getId())).isFalse();
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject()).isNull();

            workspace.setProject(project);
            workspace = workspaceRepository.saveAndFlush(workspace);
            assertThat(assignmentWriter.assignIfUnchanged(
                    workspace.getId(), organization, secondProject, project.getId())).isTrue();
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                    .isEqualTo(secondProject.getId());

            Organization changed = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
            changed.setDefault_project_id(null);
            organizationRepository.saveAndFlush(changed);
            assertThat(assignmentWriter.assignIfUnchanged(
                    workspace.getId(), organization, secondProject, secondProject.getId())).isFalse();
        } finally {
            Organization restored = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
            restored.setDefault_project_id(originalDefault);
            organizationRepository.saveAndFlush(restored);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void scheduledProjectAssignmentAllowsUnchangedOrExplicitPools(boolean explicitPool) {
        setupProjectPoolMove();
        if (explicitPool) {
            workspace.setInheritAgent(false);
            workspace.setAgent(projectAgent);
            workspace = workspaceRepository.saveAndFlush(workspace);
        } else {
            secondProject.setInheritAgent(false);
            secondProject.setDefaultAgent(projectAgent);
            secondProject = projectRepository.saveAndFlush(secondProject);
        }
        assignmentWriter.assign(workspace.getId(), secondProject);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                .isEqualTo(secondProject.getId());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void atomicProjectPoolChangeAndWorkspaceMoveRejectActiveRuns(boolean projectFirst) {
        setupProjectPoolMove();
        secondProject.setInheritAgent(false);
        secondProject.setDefaultAgent(projectAgent);
        secondProject = projectRepository.saveAndFlush(secondProject);
        String workspaceUpdate = """
                {"op":"update","href":"/organization/%s/workspace/%s",
                 "data":{"type":"workspace","id":"%s","relationships":{"project":{"data":
                 {"type":"project","id":"%s"}}}}}
                """.formatted(ORGANIZATION_ID, workspace.getId(), workspace.getId(), secondProject.getId());
        String projectUpdate = """
                {"op":"update","href":"/organization/%s/project/%s",
                 "data":{"type":"project","id":"%s","relationships":{"defaultAgent":{"data":
                 {"type":"agent","id":"%s"}}}}}
                """.formatted(ORGANIZATION_ID, secondProject.getId(), secondProject.getId(), agent.getId());
        String operations = projectFirst ? projectUpdate + "," + workspaceUpdate : workspaceUpdate + "," + projectUpdate;
        String atomic = "application/vnd.api+json; ext=\"https://jsonapi.org/ext/atomic\"";
        var response = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", atomic, "Accept", atomic)
                .body("{\"atomic:operations\":[" + operations + "]}")
                .post("/api/v1/operations");
        assertThat(response.statusCode()).as(response.asString()).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                .isEqualTo(project.getId());
    }

    @Test
    void unflushedNewProjectPoolIsConsideredForWorkspaceAssignment() {
        setupProjectPoolMove();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Workspace current = entityManager.find(Workspace.class, workspace.getId());
            Project target = new Project();
            target.setName("unflushed-pool-project");
            target.setOrganization(current.getOrganization());
            target.setInheritAgent(false);
            target.setDefaultAgent(entityManager.find(Agent.class, agent.getId()));
            entityManager.persist(target);
            current.setProject(target);
            assertThatThrownBy(() -> workspaceExecutionModeHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                    LifeCycleHookBinding.TransactionPhase.PREFLUSH, current, null, Optional.empty()))
                    .isInstanceOf(WorkspaceManagementException.class)
                    .hasMessageContaining("Agent pool");
        });
    }

    private void setupProjectPoolMove() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        agent = new Agent();
        agent.setName("move-org-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        organization.setDefaultAgent(agent);
        organization = organizationRepository.save(organization);
        projectAgent = new Agent();
        projectAgent.setName("move-project-agent");
        projectAgent.setUrl("http://example.test");
        projectAgent.setOrganization(organization);
        projectAgent = agentRepository.save(projectAgent);
        project = new Project();
        project.setName("pool-move-source");
        project.setOrganization(organization);
        project.setInheritAgent(false);
        project.setDefaultAgent(projectAgent);
        project = projectRepository.save(project);
        secondProject = new Project();
        secondProject.setName("pool-move-target");
        secondProject.setOrganization(organization);
        secondProject = projectRepository.save(secondProject);
        workspace = createActiveWorkspace(organization, project, true);
        job = createActiveJob(organization, workspace);
        job.setStatus(JobStatus.waitingApproval);
        job = jobRepository.save(job);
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

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void atomicProjectModeChangeAndWorkspaceMoveRejectActiveRuns(boolean projectFirst) {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        project = new Project();
        project.setName("atomic-source-project");
        project.setOrganization(organization);
        project = projectRepository.save(project);
        secondProject = new Project();
        secondProject.setName("atomic-target-project");
        secondProject.setOrganization(organization);
        secondProject = projectRepository.save(secondProject);
        workspace = new Workspace();
        workspace.setName("atomic-moving-workspace");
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
                 "data":{"type":"workspace","id":"%s","relationships":{"project":{"data":
                 {"type":"project","id":"%s"}}}}}
                """.formatted(ORGANIZATION_ID, workspace.getId(), workspace.getId(), secondProject.getId());
        String projectUpdate = """
                {"op":"update","href":"/organization/%s/project/%s",
                 "data":{"type":"project","id":"%s","attributes":{"defaultExecutionMode":"local"}}}
                """.formatted(ORGANIZATION_ID, secondProject.getId(), secondProject.getId());
        String operations = projectFirst ? projectUpdate + "," + workspaceUpdate : workspaceUpdate + "," + projectUpdate;
        String atomic = "application/vnd.api+json; ext=\"https://jsonapi.org/ext/atomic\"";
        int status = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", atomic, "Accept", atomic)
                .body("{\"atomic:operations\":[" + operations + "]}")
                .post("/api/v1/operations").then().extract().statusCode();
        assertThat(status).isEqualTo(409);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getEffectiveExecutionMode())
                .isEqualTo(ExecutionMode.remote);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void atomicOrganizationChangeAndWorkspaceInheritanceRejectActiveRuns(boolean organizationFirst) {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = new Workspace();
        workspace.setName("atomic-organization-workspace");
        workspace.setOrganization(organization);
        workspace.setInheritExecutionMode(false);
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
                 "data":{"type":"workspace","id":"%s","attributes":{"inheritExecutionMode":true}}}
                """.formatted(ORGANIZATION_ID, workspace.getId(), workspace.getId());
        String organizationUpdate = """
                {"op":"update","href":"/organization/%s",
                 "data":{"type":"organization","id":"%s","attributes":{"executionMode":"local"}}}
                """.formatted(ORGANIZATION_ID, ORGANIZATION_ID);
        String operations = organizationFirst ? organizationUpdate + "," + workspaceUpdate
                : workspaceUpdate + "," + organizationUpdate;
        String atomic = "application/vnd.api+json; ext=\"https://jsonapi.org/ext/atomic\"";
        var response = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", atomic, "Accept", atomic)
                .body("{\"atomic:operations\":[" + operations + "]}")
                .post("/api/v1/operations");
        assertThat(response.statusCode()).as(response.asString()).isEqualTo(409);
    }

    @ParameterizedTest
    @ValueSource(strings = { "remote", "local" })
    void unflushedProjectAssignmentChecksEffectiveMode(String targetMode) {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = new Workspace();
        workspace.setName("unflushed-project-workspace");
        workspace.setOrganization(organization);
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

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Workspace current = entityManager.find(Workspace.class, workspace.getId());
            Project created = new Project();
            created.setName("unflushed-project");
            created.setOrganization(current.getOrganization());
            created.setDefaultExecutionMode(targetMode);
            entityManager.persist(created);
            assertThat(jdbc.queryForObject("select count(*) from project where id = ?", Integer.class,
                    created.getId().toString())).isZero();
            current.setProject(created);
            var invoke = (org.assertj.core.api.ThrowableAssert.ThrowingCallable) () ->
                    workspaceExecutionModeHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                            LifeCycleHookBinding.TransactionPhase.PREFLUSH, current, null, Optional.empty());
            if ("local".equals(targetMode)) {
                assertThatThrownBy(invoke).isInstanceOf(WorkspaceManagementException.class);
            } else {
                assertThatCode(invoke).doesNotThrowAnyException();
            }
        });
    }

    @Test
    void unflushedProjectModeChangeIsConsideredForWorkspaceAssignment() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        project = new Project();
        project.setName("unflushed-mode-project");
        project.setOrganization(organization);
        project = projectRepository.save(project);
        workspace = new Workspace();
        workspace.setName("unflushed-mode-workspace");
        workspace.setOrganization(organization);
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

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Workspace current = entityManager.find(Workspace.class, workspace.getId());
            Project target = entityManager.find(Project.class, project.getId());
            target.setDefaultExecutionMode("local");
            current.setProject(target);
            assertThatThrownBy(() -> workspaceExecutionModeHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                    LifeCycleHookBinding.TransactionPhase.PREFLUSH, current, null, Optional.empty()))
                    .isInstanceOf(WorkspaceManagementException.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "remote", "local" })
    void atomicNewProjectAssignmentChecksActiveRun(String targetMode) {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = new Workspace();
        workspace.setName("atomic-new-project-workspace");
        workspace.setOrganization(organization);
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

        String atomic = "application/vnd.api+json; ext=\"https://jsonapi.org/ext/atomic\"";
        String body = """
                {"atomic:operations":[
                  {"op":"add","href":"/organization/%s/project","data":{"type":"project","lid":"new-project",
                    "attributes":{"name":"atomic-new-project","defaultExecutionMode":"%s"}}},
                  {"op":"update","href":"/organization/%s/workspace/%s",
                    "data":{"type":"workspace","id":"%s","relationships":{"project":{"data":
                    {"type":"project","lid":"new-project"}}}}}
                ]}
                """.formatted(ORGANIZATION_ID, targetMode, ORGANIZATION_ID, workspace.getId(), workspace.getId());
        var response = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", atomic, "Accept", atomic)
                .body(body).post("/api/v1/operations");
        if ("remote".equals(targetMode) && response.statusCode() == 200) {
            UUID projectId = UUID.fromString(jdbc.queryForObject(
                    "select id from project where name = ?", String.class, "atomic-new-project"));
            project = projectRepository.findById(projectId).orElseThrow();
        }
        assertThat(response.statusCode()).as(response.asString()).isEqualTo("local".equals(targetMode) ? 409 : 200);
    }

    @Test
    void lockedOrganizationModeReadDoesNotFlushPendingChanges() {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Organization organization = entityManager.find(Organization.class, ORGANIZATION_ID);
            organization.setExecutionMode(ExecutionMode.local);
            assertThat(organizationRepository.lockExecutionMode(ORGANIZATION_ID)).contains(ExecutionMode.remote);
            assertThat(jdbc.queryForObject("select execution_mode from organization where id = ?",
                    String.class, ORGANIZATION_ID.toString())).isEqualTo("remote");
        });
    }

    @Test
    void modeGuardRejectsAnUnflushedJobActivation() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = new Workspace();
        workspace.setName("unflushed-job-workspace");
        workspace.setOrganization(organization);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
        job = new Job();
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        job.setStatus(JobStatus.completed);
        job = jobRepository.save(job);

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Workspace current = entityManager.find(Workspace.class, workspace.getId());
            entityManager.find(Job.class, job.getId()).setStatus(JobStatus.pending);
            assertThatThrownBy(() -> executionModeGuard.ensureNoActiveWorkspaceRuns(current))
                    .isInstanceOf(WorkspaceManagementException.class);
        });
    }

    @Test
    void modeGuardRejectsANewJobInTheAtomicRequest() {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        workspace = new Workspace();
        workspace.setName("atomic-new-job-workspace");
        workspace.setOrganization(organization);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Workspace current = entityManager.find(Workspace.class, workspace.getId());
            Job pending = new Job();
            pending.setWorkspace(current);
            com.yahoo.elide.core.RequestScope request = mock(com.yahoo.elide.core.RequestScope.class);
            @SuppressWarnings("unchecked")
            PersistentResource<Job> resource = mock(PersistentResource.class);
            when(resource.getObject()).thenReturn(pending);
            when(request.getNewResources()).thenReturn(Set.of(resource));
            assertThatThrownBy(() -> executionModeGuard.ensureNoActiveWorkspaceRuns(current, request))
                    .isInstanceOf(WorkspaceManagementException.class);
        });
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
    void organizationAdminAndSuperuserCanChangeExecutionSettings() {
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

        assertThat(executionSettingsPermission(token)).isTrue();
        assertThat(patch(token, "{\"executionMode\":\"local\"}")).isEqualTo(204);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getExecutionMode())
                .isEqualTo(ExecutionMode.local);
        assertThat(patch(token, "{\"description\":\"not permitted\"}")).isEqualTo(403);
        String superuserToken = generatePAT("TERRAKUBE_ADMIN");
        assertThat(executionSettingsPermission(superuserToken)).isTrue();
        assertThat(patch(superuserToken, "{\"executionMode\":\"remote\"}")).isEqualTo(204);
        agent = new Agent();
        agent.setName("org-admin-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        assertThat(patchAgent(token, agent)).isEqualTo(204);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent().getId())
                .isEqualTo(agent.getId());
        projectAgent = new Agent();
        projectAgent.setName("superuser-execution-agent");
        projectAgent.setUrl("http://example.test");
        projectAgent.setOrganization(organization);
        projectAgent = agentRepository.save(projectAgent);
        assertThat(patchAgent(superuserToken, projectAgent)).isEqualTo(204);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent().getId())
                .isEqualTo(projectAgent.getId());
    }

    @ParameterizedTest
    @ValueSource(strings = { "custom", "write" })
    void workspaceManagersCannotChangeOrganizationExecutionSettings(String role) {
        Organization organization = organizationRepository.findById(ORGANIZATION_ID).orElseThrow();
        team = new Team();
        team.setName("CUSTOM_EXECUTION_MANAGER");
        team.setOrganization(organization);
        team.setRole(role);
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(true);
        team.setManageModule(false);
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        team = teamRepository.save(team);
        String token = generatePAT("CUSTOM_EXECUTION_MANAGER");

        agent = new Agent();
        agent.setName("unauthorized-execution-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        assertThat(executionSettingsPermission(token)).isFalse();
        assertThat(patch(token, "{\"executionMode\":\"local\"}")).isEqualTo(403);
        assertThat(patchAgent(token, agent)).isEqualTo(403);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getExecutionMode())
                .isEqualTo(ExecutionMode.remote);
        assertThat(organizationRepository.findById(ORGANIZATION_ID).orElseThrow().getDefaultAgent()).isNull();
    }

    private boolean executionSettingsPermission(String token) {
        return given().header("Authorization", "Bearer " + token)
                .get("/access-token/v1/teams/permissions/organization/" + ORGANIZATION_ID)
                .then().extract().jsonPath().getBoolean("manageExecutionSettings");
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

    private int patchProjectAgent(String token, Agent selectedAgent) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId()
                        + "\",\"relationships\":{\"defaultAgent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                        + selectedAgent.getId() + "\"}}}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/project/" + project.getId())
                .then().extract().statusCode();
    }

    private int patchProjectInheritance(String token, boolean inheritAgent) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId()
                        + "\",\"attributes\":{\"inheritAgent\":" + inheritAgent + "}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/project/" + project.getId())
                .then().extract().statusCode();
    }

    private int patchWorkspaceAgent(String token, Workspace selectedWorkspace, Agent selectedAgent) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + selectedWorkspace.getId()
                        + "\",\"relationships\":{\"agent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                        + selectedAgent.getId() + "\"}}}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + selectedWorkspace.getId())
                .then().extract().statusCode();
    }

    private int patchWorkspaceInheritance(String token, Workspace selectedWorkspace, boolean inheritAgent) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + selectedWorkspace.getId()
                        + "\",\"attributes\":{\"inheritAgent\":" + inheritAgent + "}}}")
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + selectedWorkspace.getId())
                .then().extract().statusCode();
    }

    private Workspace createActiveWorkspace(Organization organization, Project selectedProject, boolean inheritAgent) {
        Workspace created = new Workspace();
        created.setName("active-agent-guard-" + UUID.randomUUID());
        created.setOrganization(organization);
        created.setProject(selectedProject);
        created.setInheritAgent(inheritAgent);
        created.setSource("empty");
        created.setBranch("remote-content");
        created.setTerraformVersion("1.6.0");
        return workspaceRepository.save(created);
    }

    private Job createActiveJob(Organization organization, Workspace selectedWorkspace) {
        Job created = new Job();
        created.setOrganization(organization);
        created.setWorkspace(selectedWorkspace);
        created.setStatus(JobStatus.pending);
        return jobRepository.save(created);
    }

    private Team createExecutionAdmin(Organization organization) {
        Team admin = new Team();
        admin.setName("ACTIVE_AGENT_ADMIN_" + UUID.randomUUID().toString().replace("-", ""));
        admin.setOrganization(organization);
        admin.setRole("admin");
        admin.setManageState(true);
        admin.setManageCollection(true);
        admin.setManageJob(true);
        admin.setManageWorkspace(true);
        admin.setManageModule(true);
        admin.setManageProvider(true);
        admin.setManageVcs(true);
        admin.setManageTemplate(true);
        admin.setManagePolicies(true);
        admin.setPlanJob(true);
        admin.setApproveJob(true);
        admin.setDestroyJob(true);
        return teamRepository.save(admin);
    }
}
