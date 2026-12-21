package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockitoAnnotations;
import org.mockito.Mockito;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.migrate.WorkspaceMigrationWriter;
import io.terrakube.api.plugin.scheduler.workspace.MigrateWorkspaceProjectJob;
import io.terrakube.api.plugin.scheduler.workspace.ScheduleWorkspaceMigrationService;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceMigrationPending;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;

// A project's defaults fill in what a new workspace's request left out.
class ProjectDefaultsTests extends ServerApplicationTests {

    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";

    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private io.terrakube.api.repository.TemplateRepository templateRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private WorkspaceMigrationPending migrationPending;
    @Autowired
    private WorkspaceProjectAssignmentWriter assignmentWriter;
    @Autowired
    private WorkspaceMigrationWriter workspaceMigrationWriter;
    @Autowired
    private MigrateWorkspaceProjectJob migrationJob;
    @Autowired
    private ScheduleWorkspaceMigrationService migrationScheduler;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private ExecutionModeGuard executionModeGuard;

    private Project project;
    private String previousDefaultProjectId;
    private final List<String> names = new ArrayList<>();
    private final List<UUID> extraProjectIds = new ArrayList<>();

    @BeforeEach
    void seed() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        previousDefaultProjectId = organization.getDefault_project_id();
        project = new Project();
        project.setName("defaults-" + UUID.randomUUID());
        project.setOrganization(organization);
        project.setDefaultExecutionMode("local");
        project.setDefaultTerraformVersion("1.9.8");
        project.setDefaultTemplate("11111111-1111-4111-8111-111111111111");
        project = projectRepository.save(project);
    }

    @AfterEach
    void cleanUp() {
        for (String name : names) {
            jdbcTemplate.update("delete from workspace where name = ?", name);
        }
        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        organization.setDefault_project_id(previousDefaultProjectId);
        organizationRepository.saveAndFlush(organization);
        jdbcTemplate.update("delete from access where workspace_id in "
                        + "(select id from workspace where project_id = ?)",
                project.getId().toString());
        jdbcTemplate.update("delete from workspace where project_id = ?", project.getId().toString());
        jdbcTemplate.update("delete from project where id = ?", project.getId().toString());
        for (UUID projectId : extraProjectIds) {
            jdbcTemplate.update("delete from project where id = ?", projectId.toString());
        }
    }

    @Test
    void aWorkspaceCreatedWithoutAProjectUsesTheOrganizationDefault() {
        setOrganizationDefaultProject();
        Workspace created = createWithoutProject(false);

        assertThat(created.getProject().getId()).isEqualTo(project.getId());
    }

    @Test
    void anExplicitNoProjectChoiceIsNotReplacedByTheOrganizationDefault() {
        setOrganizationDefaultProject();
        Workspace created = createWithoutProject(true);

        assertThat(created.getProject()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graphQlWorkspaceCreationHandlesExplicitNullWithoutServerError(boolean explicitNull) {
        setOrganizationDefaultProject();
        String name = "defaults-graphql-" + UUID.randomUUID();
        names.add(name);
        String query = "mutation { workspace(op: UPSERT, data: {name: \"" + name
                + "\", source: \"empty\", branch: \"remote-content\", terraformVersion: \"1.9.8\","
                + " organization: {id: \"" + ORG + "\"}" + (explicitNull ? ", project: null" : "")
                + "}) { edges { node { id } } } }";
        String response = given().headers("Authorization",
                        "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/json")
                .body("{\"query\":\"" + query.replace("\"", "\\\"") + "\"}")
                .post("/graphql/api/v1").then().statusCode(200).extract().asString();
        var created = workspaceRepository.findAll().stream().filter(w -> name.equals(w.getName())).findFirst();
        if (explicitNull) {
            assertThat(response).contains("\"errors\"");
            assertThat(created).isEmpty();
        } else {
            assertThat(response).doesNotContain("\"errors\"");
            assertThat(created).isPresent();
            assertThat(created.orElseThrow().getProject().getId()).isEqualTo(project.getId());
        }
    }

    @Test
    void defaultProjectCannotBeDeletedUntilTheDefaultIsCleared() {
        setOrganizationDefaultProject();
        String path = "/api/v1/organization/" + ORG + "/project/" + project.getId();

        given().header("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .delete(path).then().log().ifValidationFails().statusCode(HttpStatus.CONFLICT.value())
                .body(org.hamcrest.Matchers.containsString("default project"));
        assertThat(projectRepository.findById(project.getId())).isPresent();
        assertThat(createWithoutProject(false).getProject().getId()).isEqualTo(project.getId());

        for (String name : names) {
            jdbcTemplate.update("delete from workspace where name = ?", name);
        }
        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        organization.setDefault_project_id(null);
        organizationRepository.saveAndFlush(organization);
        given().header("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .delete(path).then().log().ifValidationFails().statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void defaultProjectCannotBeMovedUntilTheDefaultIsCleared() {
        project.setDefaultTemplate(null);
        project = projectRepository.saveAndFlush(project);
        setOrganizationDefaultProject();
        String targetId = "f5365c9e-bc11-4781-b649-45a281ccdd4a";
        String path = "/api/v1/organization/" + ORG + "/project/" + project.getId() + "/relationships/organization";
        String body = "{\"data\":{\"type\":\"organization\",\"id\":\"" + targetId + "\"}}";

        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"),
                        "Content-Type", "application/vnd.api+json")
                .body(body).patch(path).then().log().ifValidationFails().statusCode(HttpStatus.CONFLICT.value())
                .body(org.hamcrest.Matchers.containsString("default project"));
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(UUID.fromString(ORG));

        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        organization.setDefault_project_id(null);
        organizationRepository.saveAndFlush(organization);
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"),
                        "Content-Type", "application/vnd.api+json")
                .body(body).patch(path).then().log().ifValidationFails().statusCode(HttpStatus.NO_CONTENT.value());
        assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                .isEqualTo(UUID.fromString(targetId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingOrMovingWaitsForAConcurrentDefaultChange(boolean move) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        project.setDefaultTemplate(null);
        project = projectRepository.saveAndFlush(project);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var settingDefault = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization organization = organizationRepository.lockForUpdate(UUID.fromString(ORG)).orElseThrow();
                organization.setDefault_project_id(project.getId().toString());
                organizationRepository.saveAndFlush(organization);
                locked.countDown();
                await(release);
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                var change = workers.submit(() -> {
                    String path = "/api/v1/organization/" + ORG + "/project/" + project.getId();
                    if (move) {
                        return given().headers("Authorization", "Bearer " + token,
                                        "Content-Type", "application/vnd.api+json")
                                .body("{\"data\":{\"type\":\"organization\","
                                        + "\"id\":\"f5365c9e-bc11-4781-b649-45a281ccdd4a\"}}")
                                .patch(path + "/relationships/organization").statusCode();
                    }
                    return given().header("Authorization", "Bearer " + token).delete(path).statusCode();
                });
                assertThatThrownBy(() -> change.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                settingDefault.get(10, TimeUnit.SECONDS);
                assertThat(change.get(10, TimeUnit.SECONDS)).isEqualTo(HttpStatus.CONFLICT.value());
                assertThat(projectRepository.findById(project.getId()).orElseThrow().getOrganization().getId())
                        .isEqualTo(UUID.fromString(ORG));
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settingDefaultWaitsForDeletionOrMovementAndRejectsTheProject(boolean move) throws Exception {
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String token = generatePAT("TERRAKUBE_ADMIN");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var change = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization source = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
                if (move) {
                    Organization target = organizationRepository.findById(
                            UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a")).orElseThrow();
                    executionModeGuard.lockOrganizations(source, target);
                    Project moving = projectRepository.findById(project.getId()).orElseThrow();
                    moving.setOrganization(target);
                    projectRepository.save(moving);
                } else {
                    executionModeGuard.lockOrganization(source);
                    projectRepository.deleteById(project.getId());
                }
                projectRepository.flush();
                deleted.countDown();
                await(release);
            }));
            try {
                assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
                String body = "{\"data\":{\"type\":\"organization\",\"id\":\"" + ORG
                        + "\",\"attributes\":{\"default_project_id\":\"" + project.getId() + "\"}}}";
                var settingDefault = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body(body).patch("/api/v1/organization/" + ORG).statusCode());
                assertThatThrownBy(() -> settingDefault.get(300, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                release.countDown();
                change.get(10, TimeUnit.SECONDS);
                assertThat(settingDefault.get(10, TimeUnit.SECONDS)).isEqualTo(HttpStatus.BAD_REQUEST.value());
                assertThat(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow().getDefault_project_id())
                        .isNotEqualTo(project.getId().toString());
            } finally {
                release.countDown();
            }
        }
    }

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the concurrent transaction");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for the concurrent transaction", e);
        }
    }

    @Test
    void migrationRecoveryDoesNotAssignWorkspacesCreatedAfterTheDefaultWasSet() throws Exception {
        pauseScheduler();
        UUID staleProjectId = UUID.randomUUID();
        JobKey staleJobKey = new JobKey("WorkspaceMigration_" + ORG + "_" + staleProjectId,
                "WorkspaceMigrationGroup");
        try {
            Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
            organization.setDefault_project_id(null);
            organizationRepository.saveAndFlush(organization);
            Workspace existing = createWithoutProject(true);

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"),
                            "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"organization\",\"id\":\"" + ORG
                            + "\",\"attributes\":{\"default_project_id\":\"" + project.getId() + "\"}}}")
                    .when()
                    .patch("/api/v1/organization/" + ORG)
                    .then()
                    .log().ifValidationFails()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            Workspace optedOut = createWithoutProject(true);
            assertThat(migrationPending.contains(existing.getId(), organization.getId(), project.getId())).isTrue();
            assertThat(migrationPending.contains(optedOut.getId(), organization.getId(), project.getId())).isFalse();
            assertThat(assignmentWriter.assignPendingIfUnchanged(optedOut.getId(), organization, project, null))
                    .isFalse();
            jdbcTemplate.update("delete from workspace_project_migration where organization_id = ? and workspace_id <> ?",
                    ORG, existing.getId().toString());
            JobKey jobKey = new JobKey("WorkspaceMigration_" + ORG + "_" + project.getId(), "WorkspaceMigrationGroup");
            scheduler.deleteJob(jobKey);
            migrationScheduler.triggerWorkspaceMigration(ORG, staleProjectId.toString());
            assertThat(scheduler.checkExists(staleJobKey)).isTrue();
            migrationScheduler.recoverPendingMigrations();
            assertThat(scheduler.checkExists(jobKey)).isTrue();
            assertThat(scheduler.checkExists(staleJobKey)).isTrue();
            JobDataMap data = new JobDataMap();
            data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, ORG);
            data.put(MigrateWorkspaceProjectJob.PROJECT_ID, project.getId().toString());
            JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
            when(context.getMergedJobDataMap()).thenReturn(data);
            migrationJob.execute(context);

            assertThat(workspaceRepository.findById(existing.getId()).orElseThrow().getProject().getId())
                    .isEqualTo(project.getId());
            assertThat(workspaceRepository.findById(optedOut.getId()).orElseThrow().getProject()).isNull();
            assertThat(migrationPending.migrations()).doesNotContain(
                    new WorkspaceMigrationPending.Migration(organization.getId(), project.getId()));
            scheduler.deleteJob(jobKey);
            migrationScheduler.recoverPendingMigrations();
            assertThat(scheduler.checkExists(jobKey)).isFalse();
        } finally {
            scheduler.deleteJob(new JobKey("WorkspaceMigration_" + ORG + "_" + project.getId(), "WorkspaceMigrationGroup"));
            scheduler.deleteJob(staleJobKey);
            resumeScheduler();
        }
    }

    @Test
    void movingPendingWorkspaceClearsOldCandidateBeforeTargetDefaultSnapshot() {
        UUID sourceId = UUID.fromString(ORG);
        UUID targetId = UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a");
        Organization target = organizationRepository.findById(targetId).orElseThrow();
        String previousTargetDefault = target.getDefault_project_id();

        Project targetProject = new Project();
        targetProject.setName("defaults-move-target-" + UUID.randomUUID());
        targetProject.setOrganization(target);
        targetProject.setDefaultExecutionMode("local");
        targetProject.setDefaultTerraformVersion("1.9.8");
        targetProject = projectRepository.save(targetProject);
        extraProjectIds.add(targetProject.getId());

        try {
            Workspace workspace = createWithoutProject(true);
            Project finalTargetProject = targetProject;
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization currentSource = organizationRepository.findById(sourceId).orElseThrow();
                currentSource.setDefault_project_id(project.getId().toString());
                organizationRepository.saveAndFlush(currentSource);
                migrationPending.replace(currentSource);
            });
            assertThat(migrationPending.contains(workspace.getId(), sourceId, project.getId())).isTrue();

            workspaceMigrationWriter.move(workspace.getId(), sourceId, targetId);

            assertThat(migrationPending.contains(workspace.getId(), sourceId, project.getId())).isFalse();
            jdbcTemplate.update("insert into workspace_project_migration (workspace_id, organization_id, project_id) "
                            + "values (?, ?, ?)",
                    workspace.getId().toString(), sourceId.toString(), project.getId().toString());

            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization currentTarget = organizationRepository.findById(targetId).orElseThrow();
                currentTarget.setDefault_project_id(finalTargetProject.getId().toString());
                organizationRepository.saveAndFlush(currentTarget);
                migrationPending.replace(currentTarget);
            });

            assertThat(migrationPending.contains(workspace.getId(), sourceId, project.getId())).isFalse();
            assertThat(migrationPending.contains(workspace.getId(), targetId, targetProject.getId())).isTrue();
        } finally {
            Organization currentTarget = organizationRepository.findById(targetId).orElseThrow();
            currentTarget.setDefault_project_id(previousTargetDefault);
            organizationRepository.saveAndFlush(currentTarget);
        }
    }

    @Test
    void anExplicitProjectChoiceTakesPrecedenceOverTheOrganizationDefault() {
        Project selectedProject = new Project();
        selectedProject.setName("defaults-selected-" + UUID.randomUUID());
        selectedProject.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        selectedProject.setDefaultTerraformVersion("1.8.7");
        selectedProject = projectRepository.save(selectedProject);
        extraProjectIds.add(selectedProject.getId());
        setOrganizationDefaultProject();

        Workspace created = create(
                "{\"name\":\"%s\",\"source\":\"empty\",\"branch\":\"remote-content\"}", selectedProject);

        assertThat(created.getProject().getId()).isEqualTo(selectedProject.getId());
        assertThat(created.getTerraformVersion()).isEqualTo("1.8.7");
    }

    @Test
    void atomicWorkspaceCreationWithoutAProjectUsesTheOrganizationDefault() {
        setOrganizationDefaultProject();
        String name = "defaults-atomic-" + UUID.randomUUID();
        names.add(name);
        String mediaType = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
        String body = "{\"atomic:operations\":[{\"op\":\"add\",\"href\":\"/organization/" + ORG
                + "/workspace\",\"data\":{\"type\":\"workspace\",\"lid\":\"" + UUID.randomUUID()
                + "\",\"attributes\":{\"name\":\"" + name
                + "\",\"source\":\"empty\",\"branch\":\"remote-content\",\"terraformVersion\":\"1.9.8\"}}}]}";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", mediaType, "Accept", mediaType)
                .body(body)
                .when()
                .post("/api/v1/operations")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value());

        Workspace created = workspaceRepository.findAll().stream()
                .filter(workspace -> name.equals(workspace.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(created.getProject().getId()).isEqualTo(project.getId());
    }

    @Test
    void atomicWorkspaceCreationUsesTheDefaultProjectUpdatedEarlierInTheRequest() throws Exception {
        pauseScheduler();
        try {
            String name = "defaults-atomic-updated-" + UUID.randomUUID();
            names.add(name);
            String mediaType = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
            String updateDefault = "{\"op\":\"update\",\"href\":\"/organization/" + ORG
                    + "\",\"data\":{\"type\":\"organization\",\"id\":\"" + ORG
                    + "\",\"attributes\":{\"default_project_id\":\"" + project.getId() + "\"}}}";
            String body = "{\"atomic:operations\":[" + updateDefault + ","
                    + atomicWorkspaceOperation(name, "\"terraformVersion\":\"1.0.0\"", "") + "]}";

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                            "Content-Type", mediaType, "Accept", mediaType)
                    .body(body)
                    .when()
                    .post("/api/v1/operations")
                    .then()
                    .log().ifValidationFails()
                    .statusCode(HttpStatus.OK.value());

            Workspace created = workspaceRepository.findAll().stream()
                    .filter(workspace -> name.equals(workspace.getName()))
                    .findFirst()
                    .orElseThrow();
            assertThat(created.getProject().getId()).isEqualTo(project.getId());
        } finally {
            JobKey jobKey = new JobKey("WorkspaceMigration_" + ORG + "_" + project.getId(),
                    "WorkspaceMigrationGroup");
            scheduler.deleteJob(jobKey);
            jdbcTemplate.update("delete from workspace_project_migration where project_id = ?",
                    project.getId().toString());
            resumeScheduler();
        }
    }

    @Test
    void atomicDefaultProjectClearAllowsDeletingThatProjectInTheSameRequest() {
        setOrganizationDefaultProject();
        String mediaType = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
        String clearDefault = "{\"op\":\"update\",\"href\":\"/organization/" + ORG
                + "\",\"data\":{\"type\":\"organization\",\"id\":\"" + ORG
                + "\",\"attributes\":{\"default_project_id\":null}}}";
        String deleteProject = "{\"op\":\"remove\",\"ref\":{\"type\":\"project\",\"id\":\""
                + project.getId() + "\"}}";
        String body = "{\"atomic:operations\":[" + clearDefault + "," + deleteProject + "]}";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS"),
                        "Content-Type", mediaType, "Accept", mediaType)
                .body(body)
                .when()
                .post("/api/v1/operations")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value());

        assertThat(projectRepository.findById(project.getId())).isEmpty();
        assertThat(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow().getDefault_project_id())
                .isNull();
    }

    @Test
    void atomicWorkspaceProjectChoicesAreIsolatedWithinTheSameRequest() {
        Project selected = new Project();
        selected.setName("defaults-selected-" + UUID.randomUUID());
        selected.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        selected.setDefaultTerraformVersion("1.8.7");
        selected = projectRepository.save(selected);
        extraProjectIds.add(selected.getId());
        setOrganizationDefaultProject();

        String omitted = "defaults-atomic-omitted-" + UUID.randomUUID();
        String noProject = "defaults-atomic-none-" + UUID.randomUUID();
        String chosen = "defaults-atomic-chosen-" + UUID.randomUUID();
        names.addAll(List.of(omitted, noProject, chosen));
        String mediaType = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
        String body = "{\"atomic:operations\":["
                + atomicWorkspaceOperation(omitted, "", "")
                + "," + atomicWorkspaceOperation(noProject, "\"terraformVersion\":\"1.0.0\"",
                        ",\"relationships\":{\"project\":{\"data\":null}}")
                + "," + atomicWorkspaceOperation(chosen, "",
                        ",\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                                + selected.getId() + "\"}}}")
                + "]}";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", mediaType, "Accept", mediaType)
                .body(body)
                .when()
                .post("/api/v1/operations")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value());

        List<Workspace> workspaces = workspaceRepository.findAll();
        assertThat(workspaces.stream().filter(w -> omitted.equals(w.getName())).findFirst().orElseThrow()
                .getProject().getId()).isEqualTo(project.getId());
        assertThat(workspaces.stream().filter(w -> omitted.equals(w.getName())).findFirst().orElseThrow()
                .getTerraformVersion()).isEqualTo("1.9.8");
        assertThat(workspaces.stream().filter(w -> noProject.equals(w.getName())).findFirst().orElseThrow()
                .getProject()).isNull();
        assertThat(workspaces.stream().filter(w -> chosen.equals(w.getName())).findFirst().orElseThrow()
                .getProject().getId()).isEqualTo(selected.getId());
        assertThat(workspaces.stream().filter(w -> chosen.equals(w.getName())).findFirst().orElseThrow()
                .getTerraformVersion()).isEqualTo("1.8.7");
    }

    @Test
    void atomicWorkspaceCreationStillRejectsAnInvalidProject() {
        setOrganizationDefaultProject();
        String name = "defaults-atomic-invalid-" + UUID.randomUUID();
        names.add(name);
        String mediaType = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
        String body = "{\"atomic:operations\":["
                + atomicWorkspaceOperation(name, "\"terraformVersion\":\"1.0.0\"",
                        ",\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                                + UUID.randomUUID() + "\"}}}")
                + "]}";

        int status = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", mediaType, "Accept", mediaType)
                .body(body)
                .when()
                .post("/api/v1/operations")
                .statusCode();

        assertThat(status).isBetween(400, 499);
        assertThat(workspaceRepository.findAll()).noneMatch(workspace -> name.equals(workspace.getName()));
    }

    private String atomicWorkspaceOperation(String name, String attributes, String relationships) {
        return "{\"op\":\"add\",\"href\":\"/organization/" + ORG + "/workspace\",\"data\":{\"type\":\"workspace\",\"lid\":\""
                + UUID.randomUUID() + "\",\"attributes\":{\"name\":\"" + name
                + "\",\"source\":\"empty\",\"branch\":\"remote-content\""
                + (attributes.isEmpty() ? "" : "," + attributes) + "}" + relationships + "}}";
    }

    @Test
    void aWorkspaceCreatedWithoutValuesGetsTheProjectDefaults() {
        Workspace created = create("{\"name\":\"%s\",\"source\":\"empty\",\"branch\":\"remote-content\"}");

        assertThat(created.getExecutionMode()).isEqualTo(ExecutionMode.local);
        assertThat(created.getTerraformVersion()).isEqualTo("1.9.8");
        assertThat(created.getDefaultTemplate()).isEqualTo("11111111-1111-4111-8111-111111111111");
    }

    @Test
    void valuesTheRequestSendsAlwaysWin() {
        Workspace created = create(
                "{\"name\":\"%s\",\"source\":\"empty\",\"branch\":\"remote-content\",\"executionMode\":\"remote\",\"terraformVersion\":\"1.14.0\",\"defaultTemplate\":\"22222222-2222-4222-8222-222222222222\"}");

        assertThat(created.getDefaultTemplate()).isEqualTo("22222222-2222-4222-8222-222222222222");
        assertThat(created.getExecutionMode()).isEqualTo(ExecutionMode.remote);
        assertThat(created.getTerraformVersion()).isEqualTo("1.14.0");
    }

    @Test
    void anUnknownDefaultExecutionModeIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId() + "\",\"attributes\":{\"defaultExecutionMode\":\"sideways\"}}}")
                .when()
                .patch("/api/v1/organization/" + ORG + "/project/" + project.getId())
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void aWorkspaceCreatedThroughTheRemoteApiGetsTheProjectDefaults() {
        Workspace created = createRemote("{\"name\":\"%s\"}");

        assertThat(created.getExecutionMode()).isEqualTo(ExecutionMode.local);
        assertThat(created.getTerraformVersion()).isEqualTo("1.9.8");
    }

    @Test
    void aRemoteWorkspaceCreatedWithoutAProjectUsesTheOrganizationDefault() {
        setOrganizationDefaultProject();
        Workspace created = createRemoteWithoutProject(false);

        assertThat(created.getProject().getId()).isEqualTo(project.getId());
        assertThat(created.getExecutionMode()).isEqualTo(ExecutionMode.local);
        assertThat(created.getTerraformVersion()).isEqualTo("1.9.8");
    }

    @Test
    void anExplicitRemoteNoProjectChoiceIsNotReplacedByTheOrganizationDefault() {
        setOrganizationDefaultProject();
        Workspace created = createRemoteWithoutProject(true);

        assertThat(created.getProject()).isNull();
    }

    @Test
    void valuesTheRemoteApiRequestSendsStillWinOverTheProject() {
        Workspace created = createRemote("{\"name\":\"%s\",\"terraform-version\":\"1.14.0\",\"execution-mode\":\"remote\"}");

        assertThat(created.getExecutionMode()).isEqualTo(ExecutionMode.remote);
        assertThat(created.getTerraformVersion()).isEqualTo("1.14.0");
    }

    @Test
    void aBlankOrPaddedDefaultTerraformVersionIsRejected() {
        for (String version : new String[] {"   ", " 1.9.8", "1.9.8 "}) {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId() + "\",\"attributes\":{\"defaultTerraformVersion\":\"" + version + "\"}}}")
                    .when()
                    .patch("/api/v1/organization/" + ORG + "/project/" + project.getId())
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        }
    }

    @Test
    void theDefaultTemplateMustBeATemplateOfTheSameOrganization() {
        io.terrakube.api.rs.template.Template real = new io.terrakube.api.rs.template.Template();
        real.setName("defaults-tpl-" + UUID.randomUUID());
        real.setOrganization(organizationRepository.findById(UUID.fromString(ORG)).orElseThrow());
        real.setTcl("ZmxvdzogW10=");
        real = templateRepository.save(real);
        io.terrakube.api.rs.template.Template foreign = new io.terrakube.api.rs.template.Template();
        foreign.setName("defaults-foreign-" + UUID.randomUUID());
        foreign.setOrganization(organizationRepository.findById(UUID.fromString("3a130a1c-d96f-4f99-83b8-58d472567e3a")).orElseThrow());
        foreign.setTcl("ZmxvdzogW10=");
        foreign = templateRepository.save(foreign);
        try {
            patchDefaultTemplate("\"" + real.getId() + "\"", HttpStatus.NO_CONTENT.value());
            patchDefaultTemplate("\"" + UUID.randomUUID() + "\"", HttpStatus.BAD_REQUEST.value());
            patchDefaultTemplate("\"" + foreign.getId() + "\"", HttpStatus.BAD_REQUEST.value());
            patchDefaultTemplate("\"not-a-template\"", HttpStatus.BAD_REQUEST.value());
            // Blank means no default, so a project can be cleared.
            patchDefaultTemplate("\"  \"", HttpStatus.NO_CONTENT.value());
        } finally {
            jdbcTemplate.update("update project set default_template = null where id = ?", project.getId().toString());
            jdbcTemplate.update("delete from template where id in (?, ?)", real.getId().toString(), foreign.getId().toString());
        }
    }

    private void patchDefaultTemplate(String value, int expectedStatus) {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project\",\"id\":\"" + project.getId() + "\",\"attributes\":{\"defaultTemplate\":" + value + "}}}")
                .when()
                .patch("/api/v1/organization/" + ORG + "/project/" + project.getId())
                .then()
                .statusCode(expectedStatus);
    }

    private Workspace createRemote(String attributesTemplate) {
        String name = "defaults-remote-" + UUID.randomUUID();
        names.add(name);
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspaces\",\"attributes\":" + String.format(attributesTemplate, name)
                        + ",\"relationships\":{\"project\":{\"data\":{\"type\":\"projects\",\"id\":\"" + project.getId() + "\"}}}}}")
                .when()
                .post("/remote/tfe/v2/organizations/simple/workspaces")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.CREATED.value());
        return workspaceRepository.findAll().stream().filter(w -> name.equals(w.getName())).findFirst().orElseThrow();
    }

    private Workspace createRemoteWithoutProject(boolean explicitNoProject) {
        String name = "defaults-remote-" + UUID.randomUUID();
        names.add(name);
        String projectRelationship = explicitNoProject ? "\"project\":{\"data\":null}" : "";
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspaces\",\"attributes\":{\"name\":\"" + name
                        + "\"},\"relationships\":{" + projectRelationship + "}}}")
                .when()
                .post("/remote/tfe/v2/organizations/simple/workspaces")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.CREATED.value());
        return workspaceRepository.findAll().stream().filter(w -> name.equals(w.getName())).findFirst().orElseThrow();
    }

    private Workspace createWithoutProject(boolean explicitNoProject) {
        String name = "defaults-ws-" + UUID.randomUUID();
        names.add(name);
        String relationship = explicitNoProject ? ",\"relationships\":{\"project\":{\"data\":null}}" : "";
        String terraformVersion = explicitNoProject ? ",\"terraformVersion\":\"1.9.8\"" : "";
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"attributes\":{\"name\":\"" + name
                        + "\",\"source\":\"empty\",\"branch\":\"remote-content\"" + terraformVersion + "}"
                        + relationship + "}}")
                .when()
                .post("/api/v1/organization/" + ORG + "/workspace")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.CREATED.value());
        return workspaceRepository.findAll().stream().filter(w -> name.equals(w.getName())).findFirst().orElseThrow();
    }

    private Workspace create(String attributesTemplate) {
        return create(attributesTemplate, project);
    }

    private Workspace create(String attributesTemplate, Project selectedProject) {
        String name = "defaults-ws-" + UUID.randomUUID();
        names.add(name);
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"attributes\":" + String.format(attributesTemplate, name)
                        + ",\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                        + selectedProject.getId() + "\"}}}}}")
                .when()
                .post("/api/v1/organization/" + ORG + "/workspace")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.CREATED.value());
        return workspaceRepository.findAll().stream().filter(w -> name.equals(w.getName())).findFirst().orElseThrow();
    }

    private void setOrganizationDefaultProject() {
        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        organization.setDefault_project_id(project.getId().toString());
        organizationRepository.saveAndFlush(organization);
    }
}
