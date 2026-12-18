package io.terrakube.api;

import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class OrganizationMovePermissionTests extends ServerApplicationTests {
    private static final UUID SOURCE_ID = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
    private static final UUID TARGET_ID = UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a");
    private static final String JSON_API = "application/vnd.api+json";

    @Autowired private AccessRepository accessRepository;
    @Autowired private ProjectAccessRepository projectAccessRepository;
    @MockitoBean private StorageTypeService storage;

    private Team sourceManager;
    private Team targetReader;
    private Project project;
    private Project targetProject;
    private Workspace workspace;
    private Agent staleAgent;
    private Agent targetAgent;
    private String token;

    @BeforeEach
    void createFixtures() {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        Organization target = organizationRepository.findById(TARGET_ID).orElseThrow();
        sourceManager = team(source, "admin");
        targetReader = team(target, "read");
        token = generatePAT(sourceManager.getName(), targetReader.getName());
        project = new Project();
        project.setName("move-project-" + UUID.randomUUID());
        project.setOrganization(source);
        project = projectRepository.save(project);
        workspace = new Workspace();
        workspace.setName("move-workspace-" + UUID.randomUUID());
        workspace.setOrganization(source);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
    }

    @AfterEach
    void removeFixtures() {
        workspaceRepository.deleteById(workspace.getId());
        projectRepository.deleteById(project.getId());
        if (targetProject != null) {
            projectRepository.deleteById(targetProject.getId());
        }
        if (staleAgent != null) {
            agentRepository.deleteById(staleAgent.getId());
        }
        if (targetAgent != null) {
            agentRepository.deleteById(targetAgent.getId());
        }
        teamRepository.delete(sourceManager);
        teamRepository.delete(targetReader);
    }

    @Test
    void sourceManagerCannotMoveProjectIntoReadOnlyOrganization() {
        assertThat(patchDescription("project", project.getId())).isEqualTo(204);
        assertThat(move("project", project.getId(), false)).isEqualTo(403);
        assertThat(move("project", project.getId(), true)).isEqualTo(403);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
    }

    @Test
    void sourceManagerCannotMoveWorkspaceIntoReadOnlyOrganization() {
        assertThat(patchDescription("workspace", workspace.getId())).isEqualTo(204);
        assertThat(move("workspace", workspace.getId(), false)).isEqualTo(403);
        assertThat(move("workspace", workspace.getId(), true)).isEqualTo(403);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
    }

    @Test
    void inverseOrganizationCollectionsCannotMoveResources() {
        assertThat(addToTargetCollection("project", project.getId())).isEqualTo(403);
        assertThat(addToTargetCollection("workspace", workspace.getId())).isEqualTo(403);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
    }

    @Test
    void projectAdminCannotMoveProjectIntoReadOnlyOrganization() {
        ProjectAccess access = new ProjectAccess();
        access.setName("MOVE_PROJECT_ADMIN_" + UUID.randomUUID().toString().replace("-", ""));
        access.setRole("admin");
        access.setProject(project);
        access = projectAccessRepository.save(access);
        try {
            token = generatePAT(access.getName(), targetReader.getName());
            assertThat(patchDescription("project", project.getId())).isEqualTo(204);
            assertThat(move("project", project.getId(), false)).isEqualTo(403);
            assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
        } finally {
            projectAccessRepository.delete(access);
        }
    }

    @Test
    void workspaceManagerCannotMoveWorkspaceIntoReadOnlyOrganization() {
        Access access = new Access();
        access.setName("MOVE_WORKSPACE_ADMIN_" + UUID.randomUUID().toString().replace("-", ""));
        access.setRole("admin");
        access.setWorkspace(workspace);
        access = accessRepository.save(access);
        try {
            token = generatePAT(access.getName(), targetReader.getName());
            assertThat(patchDescription("workspace", workspace.getId())).isEqualTo(204);
            assertThat(move("workspace", workspace.getId(), false)).isEqualTo(403);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
        } finally {
            accessRepository.delete(access);
        }
    }

    @Test
    void dedicatedMigrationRequiresManageRightsInBothOrganizations() {
        String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
        assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(403);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
        Team targetManager = team(organizationRepository.findById(TARGET_ID).orElseThrow(), "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            assertThat(move("workspace", workspace.getId(), false)).isEqualTo(403);
            assertThat(addToTargetCollection("project", project.getId())).isEqualTo(403);
            assertThat(addToTargetCollection("workspace", workspace.getId())).isEqualTo(403);
            assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(200);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(TARGET_ID);
            verify(storage).migrateToOrganization(SOURCE_ID.toString(), workspace.getId().toString(), TARGET_ID.toString());
        } finally {
            teamRepository.delete(targetManager);
        }
    }

    @Test
    void migrationValidationFailureReturnsBadRequestWithGuidance() {
        workspace.setProject(project);
        workspace = workspaceRepository.save(workspace);
        Team targetManager = team(organizationRepository.findById(TARGET_ID).orElseThrow(), "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;

            var response = given().header("Authorization", "Bearer " + token).post(path);

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.jsonPath().getString("status")).isEqualTo("error");
            assertThat(response.jsonPath().getString("message"))
                    .contains("Move the workspace out of its project before migrating it")
                    .contains("Resolve the issue and retry");
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
            verify(storage, never())
                    .migrateToOrganization(SOURCE_ID.toString(), workspace.getId().toString(), TARGET_ID.toString());
        } finally {
            teamRepository.delete(targetManager);
        }
    }

    @Test
    void migrationBlockedByActiveRunReturnsConflictWithRetryGuidance() {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        Organization target = organizationRepository.findById(TARGET_ID).orElseThrow();
        ExecutionMode originalMode = target.getExecutionMode();
        target.setExecutionMode(source.getExecutionMode() == ExecutionMode.local
                ? ExecutionMode.remote : ExecutionMode.local);
        organizationRepository.saveAndFlush(target);
        workspace.setInheritExecutionMode(true);
        workspace = workspaceRepository.saveAndFlush(workspace);
        Job active = new Job();
        active.setWorkspace(workspace);
        active.setOrganization(source);
        active.setStatus(JobStatus.waitingApproval);
        active = jobRepository.saveAndFlush(active);
        Team targetManager = team(target, "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
            var response = given().header("Authorization", "Bearer " + token).post(path);

            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(response.jsonPath().getString("status")).isEqualTo("error");
            assertThat(response.jsonPath().getString("message"))
                    .contains("active runs").contains("Wait for active runs to finish and retry");
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
            verify(storage, never())
                    .migrateToOrganization(SOURCE_ID.toString(), workspace.getId().toString(), TARGET_ID.toString());
        } finally {
            jobRepository.deleteById(active.getId());
            target.setExecutionMode(originalMode);
            organizationRepository.save(target);
            teamRepository.delete(targetManager);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationRejectsInheritedPoolChangeDuringActiveRun(boolean poolOnSource) {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        Organization target = organizationRepository.findById(TARGET_ID).orElseThrow();
        Agent originalSourceAgent = source.getDefaultAgent();
        Agent originalTargetAgent = target.getDefaultAgent();
        staleAgent = new Agent();
        staleAgent.setName("migration-pool-" + UUID.randomUUID());
        staleAgent.setUrl("http://example.test");
        staleAgent.setOrganization(poolOnSource ? source : target);
        staleAgent = agentRepository.save(staleAgent);
        source.setDefaultAgent(poolOnSource ? staleAgent : null);
        target.setDefaultAgent(poolOnSource ? null : staleAgent);
        organizationRepository.saveAndFlush(source);
        organizationRepository.saveAndFlush(target);
        workspace.setInheritAgent(true);
        workspace.setAgent(staleAgent);
        workspace.setInheritExecutionMode(false);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace = workspaceRepository.saveAndFlush(workspace);
        Job active = new Job();
        active.setWorkspace(workspace);
        active.setOrganization(source);
        active.setStatus(JobStatus.waitingApproval);
        active = jobRepository.saveAndFlush(active);
        Team targetManager = team(target, "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
            var response = given().header("Authorization", "Bearer " + token).post(path);

            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(response.jsonPath().getString("message"))
                    .contains("Agent pool").contains("Wait for active runs to finish and retry");
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getAgent().getId())
                    .isEqualTo(staleAgent.getId());
            assertThat(jobRepository.findById(active.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
            verify(storage, never())
                    .migrateToOrganization(SOURCE_ID.toString(), workspace.getId().toString(), TARGET_ID.toString());

            active.setStatus(JobStatus.completed);
            jobRepository.saveAndFlush(active);
            assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(200);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(TARGET_ID);
            Agent retained = workspaceRepository.findById(workspace.getId()).orElseThrow().getAgent();
            if (poolOnSource) {
                assertThat(retained).isNull();
            } else {
                assertThat(retained.getId()).isEqualTo(staleAgent.getId());
            }
            assertThat(jobRepository.findById(active.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(TARGET_ID);
            verify(storage).migrateToOrganization(SOURCE_ID.toString(), workspace.getId().toString(), TARGET_ID.toString());
        } finally {
            jobRepository.deleteById(active.getId());
            source.setDefaultAgent(originalSourceAgent);
            target.setDefaultAgent(originalTargetAgent);
            organizationRepository.saveAndFlush(source);
            organizationRepository.saveAndFlush(target);
            teamRepository.delete(targetManager);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationAllowsUnchangedEffectivePoolDuringActiveRun(boolean inheritPool) {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        Organization target = organizationRepository.findById(TARGET_ID).orElseThrow();
        Agent originalSourceAgent = source.getDefaultAgent();
        Agent originalTargetAgent = target.getDefaultAgent();
        source.setDefaultAgent(null);
        if (inheritPool) {
            target.setDefaultAgent(null);
        } else {
            staleAgent = new Agent();
            staleAgent.setName("migration-target-pool-" + UUID.randomUUID());
            staleAgent.setUrl("http://example.test");
            staleAgent.setOrganization(target);
            staleAgent = agentRepository.save(staleAgent);
            target.setDefaultAgent(staleAgent);
        }
        organizationRepository.saveAndFlush(source);
        organizationRepository.saveAndFlush(target);
        workspace.setInheritAgent(inheritPool);
        workspace.setAgent(null);
        workspace.setInheritExecutionMode(false);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace = workspaceRepository.saveAndFlush(workspace);
        Job active = new Job();
        active.setWorkspace(workspace);
        active.setOrganization(source);
        active.setStatus(JobStatus.waitingApproval);
        active = jobRepository.saveAndFlush(active);
        Team targetManager = team(target, "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
            assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(200);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(TARGET_ID);
        } finally {
            jobRepository.deleteById(active.getId());
            source.setDefaultAgent(originalSourceAgent);
            target.setDefaultAgent(originalTargetAgent);
            organizationRepository.saveAndFlush(source);
            organizationRepository.saveAndFlush(target);
            teamRepository.delete(targetManager);
        }
    }

    @Test
    void inheritedWorkspaceCanMoveWithStaleWorkspaceAgent() {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        staleAgent = new Agent();
        staleAgent.setName("stale-agent-" + UUID.randomUUID());
        staleAgent.setUrl("http://example.test");
        staleAgent.setOrganization(source);
        staleAgent = agentRepository.save(staleAgent);

        workspace.setAgent(staleAgent);
        workspace.setInheritAgent(true);
        workspace = workspaceRepository.save(workspace);

        Team targetManager = team(organizationRepository.findById(TARGET_ID).orElseThrow(), "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
            assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(200);

            Workspace moved = workspaceRepository.findById(workspace.getId()).orElseThrow();
            assertThat(moved.getOrganization().getId()).isEqualTo(TARGET_ID);
            assertThat(moved.isInheritAgent()).isTrue();
            assertThat(moved.getAgent()).isNull();
        } finally {
            teamRepository.delete(targetManager);
        }
    }

    @Test
    void legacyInheritedAgentDoesNotBlockRelationshipUpdatesOrPermitCrossOrganizationOverride() {
        Organization source = organizationRepository.findById(SOURCE_ID).orElseThrow();
        Organization target = organizationRepository.findById(TARGET_ID).orElseThrow();
        staleAgent = new Agent();
        staleAgent.setName("legacy-agent-" + UUID.randomUUID());
        staleAgent.setUrl("http://example.test");
        staleAgent.setOrganization(source);
        staleAgent = agentRepository.save(staleAgent);
        targetAgent = new Agent();
        targetAgent.setName("target-agent-" + UUID.randomUUID());
        targetAgent.setUrl("http://example.test");
        targetAgent.setOrganization(target);
        targetAgent = agentRepository.save(targetAgent);
        targetProject = new Project();
        targetProject.setName("target-project-" + UUID.randomUUID());
        targetProject.setOrganization(target);
        targetProject = projectRepository.save(targetProject);
        workspace.setInheritAgent(true);
        workspace = workspaceRepository.saveAndFlush(workspace);
        Team targetManager = team(target, "admin");
        try {
            token = generatePAT(sourceManager.getName(), targetManager.getName());
            String path = "/migrate/v1/workspace/" + workspace.getId() + "/moveTo/" + TARGET_ID;
            assertThat(given().header("Authorization", "Bearer " + token).post(path).statusCode()).isEqualTo(200);
            assertThat(patchTargetWorkspace("\"relationships\":{\"agent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                    + staleAgent.getId() + "\"}}}")).isEqualTo(403);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getAgent()).isNull();
            Workspace legacy = workspaceRepository.findById(workspace.getId()).orElseThrow();
            legacy.setAgent(staleAgent);
            workspaceRepository.saveAndFlush(legacy);

            assertThat(patchTargetWorkspace("\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                    + targetProject.getId() + "\"}}}")).isEqualTo(204);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getProject().getId())
                    .isEqualTo(targetProject.getId());
            assertThat(patchTargetWorkspace("\"attributes\":{\"inheritAgent\":false}")).isEqualTo(403);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().isInheritAgent()).isTrue();
            assertThat(patchTargetWorkspace("\"attributes\":{\"inheritAgent\":false},"
                    + "\"relationships\":{\"agent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                    + targetAgent.getId() + "\"}}}")).isEqualTo(204);
            Workspace updated = workspaceRepository.findById(workspace.getId()).orElseThrow();
            assertThat(updated.isInheritAgent()).isFalse();
            assertThat(updated.getAgent().getId()).isEqualTo(targetAgent.getId());
        } finally {
            teamRepository.delete(targetManager);
        }
    }

    @Test
    void sourceManagerCanStillCreateProjectsAndWorkspaces() {
        String projectId = given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                .body("{\"data\":{\"type\":\"project\",\"attributes\":{\"name\":\"create-project-"
                        + UUID.randomUUID() + "\"}}}")
                .post("/api/v1/organization/" + SOURCE_ID + "/project")
                .then().statusCode(201).extract().path("data.id");
        try {
            String workspaceId = given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                    .body("{\"data\":{\"type\":\"workspace\",\"attributes\":{\"name\":\"create-workspace-"
                            + UUID.randomUUID() + "\",\"source\":\"empty\",\"branch\":\"remote-content\","
                            + "\"terraformVersion\":\"1.6.0\"},\"relationships\":{\"project\":{\"data\":"
                            + "{\"type\":\"project\",\"id\":\"" + projectId + "\"}}}}}")
                    .post("/api/v1/organization/" + SOURCE_ID + "/workspace")
                    .then().statusCode(201).extract().path("data.id");
            workspaceRepository.deleteById(UUID.fromString(workspaceId));
        } finally {
            projectRepository.deleteById(UUID.fromString(projectId));
        }
    }

    @Test
    void superuserMustUseMigrationEndpointToMoveWorkspaces() {
        token = generatePAT("TERRAKUBE_ADMIN", targetReader.getName());
        assertThat(move("project", project.getId(), false)).isEqualTo(204);
        assertThat(move("workspace", workspace.getId(), false)).isEqualTo(400);
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(TARGET_ID);
        assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(SOURCE_ID);
    }

    @Test
    void directOrganizationChangeCannotLeaveWorkspaceJobsInSourceOrganization() {
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.pending);
        job = jobRepository.save(job);
        int jobId = job.getId();
        token = generatePAT("TERRAKUBE_ADMIN", targetReader.getName());

        try {
            assertThat(move("workspace", workspace.getId(), false)).isEqualTo(400);
            assertThat(workspaceRepository.findById(workspace.getId()).orElseThrow().getOrganization().getId())
                    .isEqualTo(SOURCE_ID);
            assertThat(jobRepository.findById(jobId).orElseThrow().getOrganization().getId()).isEqualTo(SOURCE_ID);
        } finally {
            jobRepository.deleteById(jobId);
        }
    }

    private int addToTargetCollection(String type, UUID id) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                .body("{\"data\":[{\"type\":\"" + type + "\",\"id\":\"" + id + "\"}]}")
                .post("/api/v1/organization/" + TARGET_ID + "/relationships/" + type)
                .statusCode();
    }

    private Team team(Organization organization, String role) {
        boolean admin = role.equals("admin");
        Team team = new Team();
        team.setName("MOVE_TEST_" + UUID.randomUUID().toString().replace("-", ""));
        team.setOrganization(organization);
        team.setRole(role);
        team.setManageState(admin);
        team.setManageCollection(admin);
        team.setManageJob(admin);
        team.setManageWorkspace(admin);
        team.setManageModule(admin);
        team.setManageProvider(admin);
        team.setManageVcs(admin);
        team.setManageTemplate(admin);
        team.setManagePolicies(admin);
        team.setPlanJob(admin);
        team.setApproveJob(admin);
        team.setDestroyJob(admin);
        return teamRepository.save(team);
    }

    private int patchDescription(String type, UUID id) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                .body("{\"data\":{\"type\":\"" + type + "\",\"id\":\"" + id
                        + "\",\"attributes\":{\"description\":\"updated\"}}}")
                .patch("/api/v1/organization/" + SOURCE_ID + "/" + type + "/" + id)
                .then().extract().statusCode();
    }

    private int patchTargetWorkspace(String fields) {
        return given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + workspace.getId() + "\"," + fields + "}}")
                .patch("/api/v1/organization/" + TARGET_ID + "/workspace/" + workspace.getId())
                .statusCode();
    }

    private int move(String type, UUID id, boolean relationshipEndpoint) {
        String relationship = "{\"type\":\"organization\",\"id\":\"" + TARGET_ID + "\"}";
        String body = relationshipEndpoint
                ? "{\"data\":" + relationship + "}"
                : "{\"data\":{\"type\":\"" + type + "\",\"id\":\"" + id
                        + "\",\"relationships\":{\"organization\":{\"data\":" + relationship + "}}}}";
        return given().headers("Authorization", "Bearer " + token, "Content-Type", JSON_API)
                .body(body)
                .patch("/api/v1/organization/" + SOURCE_ID + "/" + type + "/" + id
                        + (relationshipEndpoint ? "/relationships/organization" : ""))
                .then().extract().statusCode();
    }
}
