package io.terrakube.api;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.ChangeSpec;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.project.ProjectOrganizationChangeHook;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "EXECUTION_TEST_POSTGRES_HOST", matches = ".+")
class ExecutionModePostgresConcurrencyTests extends ExecutionModeConcurrencyTests {
    @Autowired private JobCreationWriter jobWriter;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProjectOrganizationChangeHook projectMoveHook;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("io.terrakube.api.plugin.datasource.type", () -> "POSTGRESQL");
        registry.add("io.terrakube.api.plugin.datasource.hostname", () -> System.getenv("EXECUTION_TEST_POSTGRES_HOST"));
        registry.add("io.terrakube.api.plugin.datasource.databasePort", () -> System.getenv("EXECUTION_TEST_POSTGRES_PORT"));
        registry.add("io.terrakube.api.plugin.datasource.databaseName", () -> System.getenv("EXECUTION_TEST_POSTGRES_DATABASE"));
        registry.add("io.terrakube.api.plugin.datasource.databaseUser", () -> System.getenv("EXECUTION_TEST_POSTGRES_USER"));
        registry.add("io.terrakube.api.plugin.datasource.databasePassword", () -> System.getenv("EXECUTION_TEST_POSTGRES_PASSWORD"));
        registry.add("io.terrakube.api.plugin.scheduler.instanceName", () -> "executionModePostgresIT");
    }

    @Test
    void changingAgentDoesNotWaitForOrganizationAfterLockingWorkspace() throws Exception {
        UUID organizationId = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
        var organization = organizationRepository.findById(organizationId).orElseThrow();
        Project project = new Project();
        project.setName("lock-order-" + UUID.randomUUID());
        project.setOrganization(organization);
        project = projectRepository.save(project);
        Agent agent = new Agent();
        agent.setName("lock-order-agent");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        Workspace workspace = new Workspace();
        workspace.setName("lock-order-" + UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setProject(project);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        workspace = workspaceRepository.save(workspace);
        UUID workspaceId = workspace.getId();
        UUID projectId = project.getId();
        UUID agentId = agent.getId();
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        given().headers("Authorization", "Bearer " + token)
                .get("/api/v1/organization/" + organizationId + "/workspace/" + workspaceId)
                .then().statusCode(200);
        CountDownLatch organizationLocked = new CountDownLatch(1);
        CountDownLatch createJob = new CountDownLatch(1);
        AtomicInteger jobId = new AtomicInteger();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var creation = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                organizationRepository.lockForUpdate(organizationId).orElseThrow();
                organizationLocked.countDown();
                try {
                    if (!createJob.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to create job");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
                Workspace current = workspaceRepository.findById(workspaceId).orElseThrow();
                Job job = new Job();
                job.setOrganization(current.getOrganization());
                job.setWorkspace(current);
                job.setStatus(JobStatus.completed);
                jobId.set(jobWriter.create(job).getId());
            }));
            try {
                assertThat(organizationLocked.await(10, TimeUnit.SECONDS)).isTrue();
                var patch = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + workspaceId
                                + "\",\"relationships\":{\"agent\":{\"data\":{\"type\":\"agent\",\"id\":\""
                                + agentId + "\"}}}}}")
                        .patch("/api/v1/organization/" + organizationId + "/workspace/" + workspaceId)
                        .then().extract().statusCode());
                assertThat(patch.get(8, TimeUnit.SECONDS)).isEqualTo(204);
                createJob.countDown();
                creation.get(10, TimeUnit.SECONDS);
                assertThat(workspaceRepository.findById(workspaceId).orElseThrow().getAgent().getId())
                        .isEqualTo(agentId);
                assertThat(jobRepository.findById(jobId.get())).isPresent();
            } finally {
                createJob.countDown();
            }
        } finally {
            if (jobId.get() != 0) {
                jobRepository.deleteById(jobId.get());
            }
            workspaceRepository.deleteById(workspaceId);
            projectRepository.deleteById(projectId);
            agentRepository.deleteById(agentId);
        }
    }

    @Test
    void creatingWorkspaceLocksOrganizationBeforeInsertingWorkspace() throws Exception {
        UUID organizationId = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
        Project project = new Project();
        project.setName("lock-order-create-" + UUID.randomUUID());
        project.setOrganization(organizationRepository.findById(organizationId).orElseThrow());
        UUID projectId = projectRepository.save(project).getId();
        String workspaceName = "lock-order-create-" + UUID.randomUUID();
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        CountDownLatch organizationLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var holder = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                organizationRepository.lockForUpdate(organizationId).orElseThrow();
                organizationLocked.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release organization");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            try {
                assertThat(organizationLocked.await(10, TimeUnit.SECONDS)).isTrue();
                var create = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"workspace\",\"attributes\":{\"name\":\"" + workspaceName
                                + "\",\"source\":\"empty\",\"branch\":\"remote-content\",\"terraformVersion\":\"1.6.0\"},"
                                + "\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                                + projectId + "\"}}}}}")
                        .post("/api/v1/organization/" + organizationId + "/workspace")
                        .then().extract().statusCode());
                awaitOrganizationLock();
                release.countDown();
                holder.get(10, TimeUnit.SECONDS);
                assertThat(create.get(10, TimeUnit.SECONDS)).isEqualTo(201);
            } finally {
                release.countDown();
            }
        } finally {
            jdbc.update("delete from workspace where name = ?", workspaceName);
            projectRepository.deleteById(projectId);
        }
    }

    @Test
    void workspaceCreationRejectsProjectMovedWhileWaitingForOrganization() throws Exception {
        UUID sourceId = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
        UUID targetId = UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a");
        Project project = new Project();
        project.setName("lock-order-move-" + UUID.randomUUID());
        project.setOrganization(organizationRepository.findById(sourceId).orElseThrow());
        UUID projectId = projectRepository.save(project).getId();
        String workspaceName = "lock-order-move-" + UUID.randomUUID();
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        CountDownLatch organizationLocked = new CountDownLatch(1);
        CountDownLatch moveProject = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var move = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Project current = projectRepository.findById(projectId).orElseThrow();
                Organization source = current.getOrganization();
                Organization target = organizationRepository.findById(targetId).orElseThrow();
                current.setOrganization(target);
                projectMoveHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                        LifeCycleHookBinding.TransactionPhase.PREFLUSH, current, null,
                        Optional.of(new ChangeSpec(null, "organization", source, target)));
                organizationLocked.countDown();
                try {
                    if (!moveProject.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to move project");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
                projectRepository.saveAndFlush(current);
            }));
            try {
                assertThat(organizationLocked.await(10, TimeUnit.SECONDS)).isTrue();
                var create = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"workspace\",\"attributes\":{\"name\":\"" + workspaceName
                                + "\",\"source\":\"empty\",\"branch\":\"remote-content\",\"terraformVersion\":\"1.6.0\"},"
                                + "\"relationships\":{\"project\":{\"data\":{\"type\":\"project\",\"id\":\""
                                + projectId + "\"}}}}}")
                        .post("/api/v1/organization/" + sourceId + "/workspace")
                        .then().extract().statusCode());
                awaitOrganizationLock();
                moveProject.countDown();
                move.get(10, TimeUnit.SECONDS);
                assertThat(create.get(10, TimeUnit.SECONDS)).isEqualTo(403);
                assertThat(jdbc.queryForObject("select count(*) from workspace where name = ?", Integer.class, workspaceName))
                        .isZero();
            } finally {
                moveProject.countDown();
            }
        } finally {
            jdbc.update("delete from workspace where name = ?", workspaceName);
            projectRepository.deleteById(projectId);
        }
    }

    private void awaitOrganizationLock() {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            var waiting = jdbc.queryForList("select lower(query) from pg_stat_activity "
                    + "where datname = current_database() and wait_event_type = 'Lock'", String.class);
            assertThat(waiting).anyMatch(sql -> sql.startsWith("select ") && sql.contains("organization")
                    && sql.contains("for "));
        });
    }
}
