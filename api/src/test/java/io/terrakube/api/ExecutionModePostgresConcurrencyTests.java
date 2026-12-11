package io.terrakube.api;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.ChangeSpec;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.project.ProjectOrganizationChangeHook;
import io.terrakube.api.rs.hooks.ExecutionAgentAssignment;
import io.terrakube.api.rs.hooks.agent.AgentReferenceHook;
import io.terrakube.api.rs.hooks.agent.AgentReferenceException;
import io.terrakube.api.rs.hooks.workspace.WorkspaceExecutionModeHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.JobKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "EXECUTION_TEST_POSTGRES_HOST", matches = ".+")
class ExecutionModePostgresConcurrencyTests extends ExecutionModeConcurrencyTests {
    @Autowired private JobCreationWriter jobWriter;
    @Autowired private ExecutionModeGuard executionModeGuard;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProjectOrganizationChangeHook projectMoveHook;
    @Autowired private ScheduleJobService scheduleJobService;
    @Autowired private EntityManager entityManager;
    @Autowired private ExecutionAgentAssignment agentAssignment;
    @Autowired private AgentReferenceHook agentReferenceHook;
    @Autowired private WorkspaceExecutionModeHook workspaceExecutionModeHook;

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
    void organizationModeReadHasBoundedLockWait() throws Exception {
        UUID organizationId = createWorkspace().getOrganization().getId();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var holder = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                organizationRepository.lockForUpdate(organizationId).orElseThrow();
                locked.countDown();
                awaitLatch(release);
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                long start = System.nanoTime();
                assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(
                        status -> organizationRepository.lockExecutionMode(organizationId)))
                        .isInstanceOf(org.springframework.dao.DataAccessException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - start))
                        .isBetween(Duration.ofSeconds(4), Duration.ofSeconds(12));
            } finally {
                release.countDown();
            }
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void workspaceModeGuardReadsProjectChangesCommittedAfterItWasLoaded() throws Exception {
        Workspace workspace = createWorkspace();
        UUID workspaceId = workspace.getId();
        UUID projectId = new TransactionTemplate(transactions).execute(status -> {
            Workspace current = entityManager.find(Workspace.class, workspaceId);
            current.setInheritExecutionMode(true);
            Project target = new Project();
            target.setName("stale-project-" + UUID.randomUUID());
            target.setOrganization(current.getOrganization());
            entityManager.persist(target);
            Job job = new Job();
            job.setWorkspace(current);
            job.setOrganization(current.getOrganization());
            job.setStatus(JobStatus.pending);
            jobRepository.save(job);
            return target.getId();
        });
        try (var workers = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                status.setRollbackOnly();
                Workspace current = entityManager.find(Workspace.class, workspaceId);
                Project target = entityManager.find(Project.class, projectId);
                assertThat(target.getDefaultExecutionMode()).isNull();
                try {
                    workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(update -> {
                        Project latest = entityManager.find(Project.class, projectId);
                        executionModeGuard.lockOrganization(latest.getOrganization());
                        latest.setDefaultExecutionMode("local");
                    })).get(10, TimeUnit.SECONDS);
                } catch (Exception exception) {
                    throw new IllegalStateException(exception);
                }
                current.setProject(target);
                assertThatThrownBy(() -> workspaceExecutionModeHook.execute(LifeCycleHookBinding.Operation.UPDATE,
                        LifeCycleHookBinding.TransactionPhase.PREFLUSH, current, null, Optional.empty()))
                        .isInstanceOf(WorkspaceManagementException.class);
            });
        }
    }

    @Test
    void agentDeletionWaitsForConcurrentAssignmentAndRejectsTheReference() throws Exception {
        Workspace workspace = createWorkspace();
        UUID organizationId = workspace.getOrganization().getId();
        Agent agent = new Agent();
        agent.setName("assignment-first");
        agent.setUrl("http://example.test");
        agent.setOrganization(workspace.getOrganization());
        UUID agentId = agentRepository.save(agent).getId();
        CountDownLatch assigned = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var assignment = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization org = organizationRepository.findById(organizationId).orElseThrow();
                Agent selected = agentRepository.findById(agentId).orElseThrow();
                agentAssignment.validate(org, selected);
                org.setDefaultAgent(selected);
                organizationRepository.saveAndFlush(org);
                assigned.countDown();
                awaitLatch(release);
            }));
            try {
                assertThat(assigned.await(10, TimeUnit.SECONDS)).isTrue();
                var deletion = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    Agent selected = agentRepository.findById(agentId).orElseThrow();
                    agentReferenceHook.execute(LifeCycleHookBinding.Operation.DELETE,
                            LifeCycleHookBinding.TransactionPhase.PREFLUSH, selected, null, Optional.empty());
                    agentRepository.delete(selected);
                }));
                assertThatThrownBy(() -> deletion.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                assignment.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> deletion.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AgentReferenceException.class);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void agentAssignmentRejectsAgentDeletedWhileWaitingForOrganizationLock() throws Exception {
        Workspace workspace = createWorkspace();
        UUID organizationId = workspace.getOrganization().getId();
        Agent agent = new Agent();
        agent.setName("deletion-first");
        agent.setUrl("http://example.test");
        agent.setOrganization(workspace.getOrganization());
        UUID agentId = agentRepository.save(agent).getId();
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch tryAssignment = new CountDownLatch(1);
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var assignment = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Organization org = organizationRepository.findById(organizationId).orElseThrow();
                Agent selected = agentRepository.findById(agentId).orElseThrow();
                loaded.countDown();
                awaitLatch(tryAssignment);
                agentAssignment.validate(org, selected);
                org.setDefaultAgent(selected);
                organizationRepository.save(org);
            }));
            try {
                assertThat(loaded.await(10, TimeUnit.SECONDS)).isTrue();
                var deletion = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    Agent selected = agentRepository.findById(agentId).orElseThrow();
                    agentReferenceHook.execute(LifeCycleHookBinding.Operation.DELETE,
                            LifeCycleHookBinding.TransactionPhase.PREFLUSH, selected, null, Optional.empty());
                    agentRepository.delete(selected);
                    agentRepository.flush();
                    deleted.countDown();
                    awaitLatch(release);
                }));
                assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
                tryAssignment.countDown();
                assertThatThrownBy(() -> assignment.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                deletion.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> assignment.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AgentReferenceException.class);
            } finally {
                tryAssignment.countDown();
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"organization", "project", "workspace"})
    void apiAgentAssignmentRejectsConcurrentDeletion(String type) throws Exception {
        UUID organizationId = UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8");
        Organization organization = organizationRepository.findById(organizationId).orElseThrow();
        Project project = null;
        Workspace workspace = null;
        if ("project".equals(type)) {
            project = new Project();
            project.setName("agent-race-" + UUID.randomUUID());
            project.setOrganization(organization);
            project = projectRepository.save(project);
        } else if ("workspace".equals(type)) {
            workspace = new Workspace();
            workspace.setName("agent-race-" + UUID.randomUUID());
            workspace.setOrganization(organization);
            workspace.setSource("empty");
            workspace.setBranch("remote-content");
            workspace.setTerraformVersion("1.6.0");
            workspace = workspaceRepository.save(workspace);
        }
        UUID targetId = switch (type) {
            case "project" -> project.getId();
            case "workspace" -> workspace.getId();
            default -> organizationId;
        };
        String path = "/api/v1/organization/" + organizationId
                + ("organization".equals(type) ? "" : "/" + type + "/" + targetId);
        String relationship = "workspace".equals(type) ? "agent" : "defaultAgent";
        Agent agent = new Agent();
        agent.setName("api-deletion-first");
        agent.setUrl("http://example.test");
        agent.setOrganization(organization);
        UUID agentId = agentRepository.save(agent).getId();
        String token = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var deletion = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Agent selected = agentRepository.findById(agentId).orElseThrow();
                agentReferenceHook.execute(LifeCycleHookBinding.Operation.DELETE,
                        LifeCycleHookBinding.TransactionPhase.PREFLUSH, selected, null, Optional.empty());
                agentRepository.delete(selected);
                agentRepository.flush();
                deleted.countDown();
                awaitLatch(release);
            }));
            try {
                assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
                var assignment = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"" + type + "\",\"id\":\"" + targetId
                                + "\",\"relationships\":{\"" + relationship + "\":{\"data\":{\"type\":\"agent\",\"id\":\""
                                + agentId + "\"}}}}}")
                        .patch(path)
                        .then().extract().statusCode());
                assertThatThrownBy(() -> assignment.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                deletion.get(10, TimeUnit.SECONDS);
                assertThat(assignment.get(10, TimeUnit.SECONDS)).isIn(404, 409);
                assertThat(agentRepository.findById(agentId)).isEmpty();
                if ("organization".equals(type)) {
                    assertThat(organizationRepository.findById(targetId).orElseThrow().getDefaultAgent()).isNull();
                } else if ("project".equals(type)) {
                    assertThat(projectRepository.findById(targetId).orElseThrow().getDefaultAgent()).isNull();
                } else {
                    assertThat(workspaceRepository.findById(targetId).orElseThrow().getAgent()).isNull();
                }
            } finally {
                release.countDown();
            }
        } finally {
            if (workspace != null) {
                workspaceRepository.deleteById(workspace.getId());
            }
            if (project != null) {
                projectRepository.deleteById(project.getId());
            }
        }
    }

    @Test
    void activeJobQueriesLockOnlyOneJobAndDoNotLockJoinedRows() throws Exception {
        LockQueryFixture fixture = createLockQueryFixture();
        for (Supplier<List<Integer>> query : activeJobQueries(fixture)) {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (var workers = Executors.newFixedThreadPool(2)) {
                var reader = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    List<Integer> ids = query.get();
                    assertThat(ids).hasSize(1);
                    assertThat(entityManager.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
                    fixture.selectedId().set(ids.getFirst());
                    locked.countDown();
                    awaitLatch(release);
                }));
                try {
                    assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                    var unrelated = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                        jdbc.update("update workspace set description = description where id = ?", fixture.workspaceId().toString());
                        jdbc.update("update organization set name = name where id = ?", fixture.organizationId().toString());
                    }));
                    unrelated.get(3, TimeUnit.SECONDS);
                    var jobUpdate = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                            jdbc.update("update job set status = status where id = ?", fixture.selectedId().get())));
                    assertThatThrownBy(() -> jobUpdate.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                    release.countDown();
                    reader.get(10, TimeUnit.SECONDS);
                    jobUpdate.get(10, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void activeJobQueriesTimeOutWhenJobRowIsLocked() throws Exception {
        LockQueryFixture fixture = createLockQueryFixture();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var writer = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                // Lock both matches so the bounded query cannot choose an unlocked row.
                jdbc.update("update job set status = status where workspace_id = ?", fixture.workspaceId().toString());
                locked.countDown();
                awaitLatch(release);
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                for (Supplier<List<Integer>> query : activeJobQueries(fixture)) {
                    long start = System.nanoTime();
                    assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> query.get()))
                            .rootCause().hasMessageContaining("canceling statement due to lock timeout");
                    assertThat(Duration.ofNanos(System.nanoTime() - start))
                            .isBetween(Duration.ofSeconds(4), Duration.ofSeconds(12));
                }
            } finally {
                release.countDown();
                writer.get(10, TimeUnit.SECONDS);
            }
        }
    }

    private LockQueryFixture createLockQueryFixture() {
        Workspace workspace = createWorkspace();
        return new TransactionTemplate(transactions).execute(status -> {
            Workspace current = workspaceRepository.findById(workspace.getId()).orElseThrow();
            Project project = new Project();
            project.setName("lock-query");
            project.setOrganization(current.getOrganization());
            project = projectRepository.save(project);
            current.setProject(project);
            current.setInheritExecutionMode(true);
            workspaceRepository.save(current);
            for (int i = 0; i < 2; i++) {
                Job job = new Job();
                job.setWorkspace(current);
                job.setOrganization(current.getOrganization());
                job.setStatus(JobStatus.pending);
                jobRepository.save(job);
            }
            return new LockQueryFixture(current.getOrganization().getId(), project.getId(), current.getId(),
                    new AtomicInteger());
        });
    }

    private List<Supplier<List<Integer>>> activeJobQueries(LockQueryFixture fixture) {
        var statuses = List.of(JobStatus.pending);
        var one = PageRequest.of(0, 1);
        return List.of(
                () -> jobRepository.lockActiveInheritingOrganizationMode(fixture.organizationId(), statuses, one),
                () -> jobRepository.lockActiveInheritingProjectMode(fixture.projectId(), statuses, one),
                () -> jobRepository.lockActiveForWorkspace(fixture.workspaceId(), statuses, one));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test transaction");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private record LockQueryFixture(UUID organizationId, UUID projectId, UUID workspaceId, AtomicInteger selectedId) {}

    @Test
    void jobCreationsInDifferentWorkspacesCanCommitConcurrently() throws Exception {
        Organization organization = organizationRepository.findById(
                UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        Workspace first = new Workspace();
        first.setName("parallel-jobs-" + UUID.randomUUID());
        first.setOrganization(organization);
        first.setInheritExecutionMode(true);
        first.setSource("empty");
        first.setBranch("remote-content");
        first.setTerraformVersion("1.6.0");
        UUID firstId = workspaceRepository.save(first).getId();
        Workspace second = new Workspace();
        second.setName("parallel-jobs-" + UUID.randomUUID());
        second.setOrganization(organization);
        second.setInheritExecutionMode(true);
        second.setSource("empty");
        second.setBranch("remote-content");
        second.setTerraformVersion("1.6.0");
        UUID secondId = workspaceRepository.save(second).getId();
        CountDownLatch firstCreated = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger firstJobId = new AtomicInteger();
        AtomicInteger secondJobId = new AtomicInteger();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var firstCreation = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Workspace workspace = workspaceRepository.findById(firstId).orElseThrow();
                Job job = new Job();
                job.setWorkspace(workspace);
                job.setOrganization(workspace.getOrganization());
                job.setStatus(JobStatus.pending);
                firstJobId.set(jobWriter.create(job).getId());
                firstCreated.countDown();
                try {
                    if (!releaseFirst.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release first creation");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            try {
                assertThat(firstCreated.await(10, TimeUnit.SECONDS)).isTrue();
                var secondCreation = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    Workspace workspace = workspaceRepository.findById(secondId).orElseThrow();
                    Job job = new Job();
                    job.setWorkspace(workspace);
                    job.setOrganization(workspace.getOrganization());
                    job.setStatus(JobStatus.pending);
                    secondJobId.set(jobWriter.create(job).getId());
                }));
                secondCreation.get(3, TimeUnit.SECONDS);
                var modeChange = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status ->
                        executionModeGuard.organizationModeChange(
                                organizationRepository.findById(organization.getId()).orElseThrow())));
                assertThatThrownBy(() -> modeChange.get(300, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                releaseFirst.countDown();
                firstCreation.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> modeChange.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(WorkspaceManagementException.class);
            } finally {
                releaseFirst.countDown();
                firstCreation.get(10, TimeUnit.SECONDS);
            }
        } finally {
            if (firstJobId.get() != 0) {
                jobRepository.deleteById(firstJobId.get());
            }
            if (secondJobId.get() != 0) {
                jobRepository.deleteById(secondJobId.get());
            }
            workspaceRepository.deleteById(firstId);
            workspaceRepository.deleteById(secondId);
        }
    }

    @Test
    void elideJobCreationDoesNotWaitForAnotherWorkspaceCreation() throws Exception {
        pauseScheduler();
        Organization organization = organizationRepository.findById(
                UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        Workspace first = new Workspace();
        first.setName("parallel-api-" + UUID.randomUUID());
        first.setOrganization(organization);
        first.setSource("empty");
        first.setBranch("remote-content");
        first.setTerraformVersion("1.6.0");
        UUID firstId = workspaceRepository.save(first).getId();
        Workspace second = new Workspace();
        second.setName("parallel-api-" + UUID.randomUUID());
        second.setOrganization(organization);
        second.setSource("empty");
        second.setBranch("remote-content");
        second.setTerraformVersion("1.6.0");
        UUID secondId = workspaceRepository.save(second).getId();
        Team team = new Team();
        team.setName("PARALLEL_API_" + UUID.randomUUID().toString().replace("-", ""));
        team.setOrganization(organization);
        team.setRole("plan");
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(false);
        team.setManageModule(false);
        team.setManageProvider(false);
        team.setManageVcs(false);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        team = teamRepository.save(team);
        CountDownLatch firstCreated = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger firstJobId = new AtomicInteger();
        String token = generatePAT(team.getName());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var firstCreation = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                firstJobId.set(jobWriter.create(pendingJob(firstId)).getId());
                firstCreated.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release first creation");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            try {
                assertThat(firstCreated.await(10, TimeUnit.SECONDS)).isTrue();
                var create = workers.submit(() -> given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"job\",\"attributes\":{\"templateReference\":"
                                + "\"2db36f7c-f549-4341-a789-315d47eb061d\"},"
                                + "\"relationships\":{\"workspace\":{\"data\":{\"type\":\"workspace\",\"id\":\""
                                + secondId + "\"}}}}}")
                        .post("/api/v1/organization/" + organization.getId() + "/job"));
                var response = create.get(8, TimeUnit.SECONDS);
                assertThat(response.statusCode()).as(response.asString()).isEqualTo(201);
            } finally {
                release.countDown();
                firstCreation.get(10, TimeUnit.SECONDS);
            }
        } finally {
            var jobs = jdbc.queryForList("select id from job where workspace_id = ?", Integer.class, secondId.toString());
            for (Integer id : jobs) {
                scheduler.deleteJob(new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + id));
                jobRepository.deleteById(id);
            }
            if (firstJobId.get() != 0) {
                jobRepository.deleteById(firstJobId.get());
            }
            workspaceRepository.deleteById(firstId);
            workspaceRepository.deleteById(secondId);
            teamRepository.delete(team);
            resumeScheduler();
        }
    }

    @Test
    void lockingWorkspaceOrganizationAlsoLocksTheWorkspaceRow() throws Exception {
        Organization organization = organizationRepository.findById(
                UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        Workspace workspace = new Workspace();
        workspace.setName("workspace-row-lock-" + UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        UUID workspaceId = workspaceRepository.save(workspace).getId();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var holder = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                assertThat(workspaceRepository.lockOrganizationId(workspaceId)).contains(organization.getId());
                locked.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release workspace lock");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                var update = workers.submit(() -> jdbc.update(
                        "update workspace set description = ? where id = ?", "changed", workspaceId.toString()));
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    var waiting = jdbc.queryForList("select lower(query) from pg_stat_activity "
                            + "where datname = current_database() and wait_event_type = 'Lock'", String.class);
                    assertThat(waiting).anyMatch(sql -> sql.startsWith("update workspace"));
                });
                release.countDown();
                holder.get(10, TimeUnit.SECONDS);
                assertThat(update.get(10, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                release.countDown();
            }
        } finally {
            workspaceRepository.deleteById(workspaceId);
        }
    }

    @Test
    void quartzSchedulingHappensAfterJobCommitAndIsSkippedOnRollback() throws Exception {
        pauseScheduler();
        Organization organization = organizationRepository.findById(
                UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        Workspace workspace = new Workspace();
        workspace.setName("postcommit-job-" + UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.6.0");
        UUID workspaceId = workspaceRepository.save(workspace).getId();
        AtomicInteger committedJob = new AtomicInteger();
        AtomicInteger rolledBackJob = new AtomicInteger();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Job job = pendingJob(workspaceId);
                committedJob.set(jobWriter.create(job).getId());
                scheduleAfterCommit(job);
                assertThat(quartzContextCount(job.getId())).isZero();
            });
            assertThat(jobRepository.findById(committedJob.get())).isPresent();
            assertThat(quartzContextCount(committedJob.get())).isEqualTo(1);

            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Job job = pendingJob(workspaceId);
                rolledBackJob.set(jobWriter.create(job).getId());
                scheduleAfterCommit(job);
                status.setRollbackOnly();
            });
            assertThat(jobRepository.findById(rolledBackJob.get())).isEmpty();
            assertThat(quartzContextCount(rolledBackJob.get())).isZero();
        } finally {
            if (committedJob.get() != 0) {
                scheduler.deleteJob(new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + committedJob.get()));
                jobRepository.deleteById(committedJob.get());
            }
            workspaceRepository.deleteById(workspaceId);
            resumeScheduler();
        }
    }

    private Job pendingJob(UUID workspaceId) {
        Workspace workspace = workspaceRepository.findById(workspaceId).orElseThrow();
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        job.setStatus(JobStatus.pending);
        return job;
    }

    private void scheduleAfterCommit(Job job) {
        try {
            scheduleJobService.createJobContextAfterCommit(job);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private int quartzContextCount(int jobId) {
        return jdbc.queryForObject("select count(*) from qrtz_job_details where job_name = ?", Integer.class,
                ScheduleJobService.PREFIX_JOB_CONTEXT + jobId);
    }

    @Test
    void changingAgentWaitsForOrganizationBeforeLockingWorkspace() throws Exception {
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
                assertThatThrownBy(() -> patch.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                createJob.countDown();
                creation.get(10, TimeUnit.SECONDS);
                assertThat(patch.get(10, TimeUnit.SECONDS)).isEqualTo(204);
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
