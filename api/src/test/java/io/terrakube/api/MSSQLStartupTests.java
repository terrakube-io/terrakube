package io.terrakube.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.terrakube.api.repository.AgentRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@Transactional
class MSSQLStartupTests {

    @MockitoBean
    private RedisTemplate<String, Object> redisTemplate;

    @MockitoBean
    private RedisMessageListenerContainer redisMessageListenerContainer;

    @Container
    private static final MSSQLServerContainer<?> mssqlServerContainer = new MSSQLServerContainer<>("mcr.microsoft.com/mssql/server:2022-latest")
            .acceptLicense();

    @DynamicPropertySource
    static void registerMSSQLProperties(DynamicPropertyRegistry registry) {
        String host = mssqlServerContainer.getHost();
        Integer port = mssqlServerContainer.getMappedPort(1433);
        String user = mssqlServerContainer.getUsername();
        String password = mssqlServerContainer.getPassword();
        String databaseName = "master";

        registry.add("io.terrakube.api.plugin.datasource.type", () -> "SQL_AZURE");
        registry.add("io.terrakube.api.plugin.datasource.hostname", () -> host);
        registry.add("io.terrakube.api.plugin.datasource.databasePort", () -> port.toString());
        registry.add("io.terrakube.api.plugin.datasource.databaseUser", () -> user);
        registry.add("io.terrakube.api.plugin.datasource.databaseName", () -> databaseName);
        registry.add("io.terrakube.api.plugin.datasource.databasePassword", () -> password);
        registry.add("io.terrakube.api.plugin.datasource.trustCertificate", () -> "true");
        registry.add("io.terrakube.api.plugin.datasource.databaseSchema", () -> "dbo");
        registry.add("spring.liquibase.default-schema", () -> "dbo");
        registry.add("spring.liquibase.liquibase-schema", () -> "dbo");
        registry.add("io.terrakube.api.plugin.scheduler.instanceName", () -> "mssqlJobDispatchOrderIT");
    }

    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private OrganizationRepository organizationRepository;
    @Autowired
    private StepRepository stepRepository;
    @Autowired
    private AgentRepository agentRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    void projectSummaryAggregateRunsOnSqlServer() {
        ProjectSummaryDatabaseCheck.run(organizationRepository, projectRepository, workspaceRepository, entityManager);
    }

    @Test
    void projectDeleteGuardQueriesRunOnSqlServer() {
        Organization organization = new Organization();
        organization.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
        organization = organizationRepository.save(organization);
        io.terrakube.api.rs.project.Project project = new io.terrakube.api.rs.project.Project();
        project.setName("project-" + UUID.randomUUID().toString().substring(0, 8));
        project.setOrganization(organization);
        project = projectRepository.save(project);

        Workspace live = workspaceIn(organization, project, false);
        Workspace removed = workspaceIn(organization, project, true);
        entityManager.flush();

        // SQL Server has no boolean literals, so these two native queries are the ones that must be proven there.
        assertThat(workspaceRepository.countLiveByProject(project.getId().toString())).isEqualTo(1);
        assertThat(workspaceRepository.detachDeletedFromProject(project.getId().toString())).isEqualTo(1);
        assertThat(live.getId()).isNotNull();
        assertThat(removed.getId()).isNotNull();
    }

    private Workspace workspaceIn(Organization organization, io.terrakube.api.rs.project.Project project, boolean deleted) {
        Workspace workspace = new Workspace();
        workspace.setName("ws-" + UUID.randomUUID().toString().substring(0, 8));
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.6.0");
        workspace.setOrganization(organization);
        workspace.setProject(project);
        workspace.setDeleted(deleted);
        return workspaceRepository.save(workspace);
    }

    @Test
    void contextLoads() {
        assertTrue(mssqlServerContainer.isRunning());
    }

    @Test
    void fifoDispatchQueriesExecuteSuccessfullyOnSqlServer() {
        Organization organization = new Organization();
        organization.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
        organization = organizationRepository.save(organization);

        Workspace workspaceA = new Workspace();
        workspaceA.setName("ws-" + UUID.randomUUID().toString().substring(0, 8));
        workspaceA.setSource("https://github.com/example/repo.git");
        workspaceA.setBranch("main");
        workspaceA.setTerraformVersion("1.6.0");
        workspaceA.setOrganization(organization);
        workspaceA = workspaceRepository.save(workspaceA);

        Workspace workspaceB = new Workspace();
        workspaceB.setName("ws-" + UUID.randomUUID().toString().substring(0, 8));
        workspaceB.setSource("https://github.com/example/repo.git");
        workspaceB.setBranch("main");
        workspaceB.setTerraformVersion("1.6.0");
        workspaceB.setOrganization(organization);
        workspaceB = workspaceRepository.save(workspaceB);

        Job older = new Job();
        older.setOrganization(organization);
        older.setWorkspace(workspaceA);
        older.setStatus(JobStatus.pending);
        older = jobRepository.save(older);

        Step olderStep = new Step();
        olderStep.setJob(older);
        olderStep.setStepNumber(100);
        olderStep.setStatus(JobStatus.pending);
        stepRepository.save(olderStep);

        Job newer = new Job();
        newer.setOrganization(organization);
        newer.setWorkspace(workspaceB);
        newer.setStatus(JobStatus.pending);
        newer = jobRepository.save(newer);

        Step newerStep = new Step();
        newerStep.setJob(newer);
        newerStep.setStepNumber(100);
        newerStep.setStatus(JobStatus.pending);
        stepRepository.save(newerStep);

        // Verify unguarded and guarded queries on older job
        assertThat(jobRepository.isJobNextInDispatchOrder(older.getId())).isTrue();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutable(older.getId())).isTrue();

        // Verify newer job is blocked behind older job
        assertThat(jobRepository.isJobNextInDispatchOrder(newer.getId())).isFalse();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutable(newer.getId())).isFalse();

        // Verify findNext queries return the older job
        assertThat(jobRepository.findNextDispatchableJobId()).isEqualTo(older.getId());
        assertThat(jobRepository.findNextDispatchableExecutableJobId()).isEqualTo(older.getId());

        // Verify queue depth count
        assertThat(jobRepository.countDispatchEligibleJobs()).isEqualTo(2);

        assertPerTargetQueues(organization, workspaceB, older, newer);

        // Dispatch-retry-aware variants (issues #3665/#3666) - CURRENT_TIMESTAMP is a portable
        // JPQL function, but this proves Hibernate's SQL Server dialect actually translates it
        // (and the whole query) correctly, not just that it compiles against Postgres.
        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(older.getId())).isTrue();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(newer.getId())).isFalse();
        assertThat(jobRepository.findNextDispatchableExecutableNotDeferredJobId()).isEqualTo(older.getId());
        assertThat(jobRepository.countDispatchEligibleNotDeferredJobs()).isEqualTo(2);

        older.setDispatchNextRetryAt(new java.util.Date(System.currentTimeMillis() + java.time.Duration.ofDays(1).toMillis()));
        jobRepository.save(older);

        // older is now in backoff: it must stop blocking newer (different workspace)...
        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(newer.getId())).isTrue();
        assertThat(jobRepository.findNextDispatchableExecutableNotDeferredJobId()).isEqualTo(newer.getId());
        assertThat(jobRepository.countDispatchEligibleNotDeferredJobs()).isEqualTo(1);

        // ...but must still block a later job in its OWN workspace (same-workspace ordering).
        Job laterInWorkspaceA = new Job();
        laterInWorkspaceA.setOrganization(organization);
        laterInWorkspaceA.setWorkspace(workspaceA);
        laterInWorkspaceA.setStatus(JobStatus.pending);
        laterInWorkspaceA = jobRepository.save(laterInWorkspaceA);
        Step laterStep = new Step();
        laterStep.setJob(laterInWorkspaceA);
        laterStep.setStepNumber(100);
        laterStep.setStatus(JobStatus.pending);
        stepRepository.save(laterStep);

        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(laterInWorkspaceA.getId())).isFalse();
    }

    // Per-target FIFO (TK-49) on SQL Server. Left out of the test above, which already has as many
    // assertions as one test should.
    private void assertPerTargetQueues(Organization organization, Workspace workspaceB, Job older, Job newer) {
        // Per-target FIFO (TK-49): the executor key is built with CASE, CAST to string, CONCAT and
        // a boolean parameter, so prove SQL Server runs it. Both jobs go to the default executor
        // and keep their order...
        assertThat(jobRepository.isJobNextInDispatchOrder(newer.getId(), true)).isFalse();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutable(newer.getId(), true)).isFalse();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(newer.getId(), true)).isFalse();
        assertThat(jobRepository.findPerTargetQueueHeadJobIds()).containsExactly(older.getId());
        assertThat(jobRepository.findPerTargetQueueHeadExecutableJobIds()).containsExactly(older.getId());
        assertThat(jobRepository.findPerTargetQueueHeadExecutableNotDeferredJobIds()).containsExactly(older.getId());

        // ...until workspace B runs on its own agent, which gives it its own queue.
        Agent agent = new Agent();
        agent.setName("agent-" + UUID.randomUUID().toString().substring(0, 8));
        agent.setUrl("http://executor-b:8090");
        agent.setOrganization(organization);
        agent = agentRepository.save(agent);
        workspaceB.setInheritAgent(false);
        workspaceB.setAgent(agent);
        workspaceRepository.saveAndFlush(workspaceB);

        assertThat(jobRepository.isJobNextInDispatchOrder(newer.getId(), true)).isTrue();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutable(newer.getId(), true)).isTrue();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(newer.getId(), true)).isTrue();
        assertThat(jobRepository.isJobNextInDispatchOrderExecutable(newer.getId(), false)).isFalse();
        assertThat(jobRepository.findPerTargetQueueHeadExecutableJobIds()).containsExactly(older.getId(), newer.getId());
        // The grouped head queries (a derived table grouped by the computed key) and the key lookup.
        assertThat(jobRepository.findPerTargetQueueHeads(true, true)).containsExactly(
                new JobRepository.QueueHead(older.getId(), "default"),
                new JobRepository.QueueHead(newer.getId(), "agent:" + agent.getId()));
        assertThat(jobRepository.findExecutorTarget(newer.getId())).contains("agent:" + agent.getId());
    }
}
