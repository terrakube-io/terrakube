package io.terrakube.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.module.StableModuleLatestMigration;
import io.terrakube.api.plugin.scheduler.trigger.RunTriggerEventDispatchService;
import io.terrakube.api.repository.AgentRepository;
import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.repository.RunTriggerEventRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.repository.WorkspaceRunTriggerRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import io.terrakube.api.rs.workspace.trigger.RunTriggerEvent;
import io.terrakube.api.rs.workspace.trigger.RunTriggerEventStatus;
import io.terrakube.api.rs.workspace.trigger.WorkspaceRunTrigger;
import liquibase.database.core.MSSQLDatabase;
import liquibase.exception.CustomChangeException;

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

    @Autowired
    private HistoryRepository historyRepository;

    @Autowired
    private WorkspaceRunTriggerRepository workspaceRunTriggerRepository;

    @Autowired
    private RunTriggerEventRepository runTriggerEventRepository;

    @Autowired
    private RunTriggerEventDispatchService runTriggerEventDispatchService;

    @Autowired
    private Scheduler scheduler;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void moduleSourceUpgradeIndexesExpandedUnicodeOnSqlServer() throws Exception {
        // Exercise the real backfill before the index exists, separate from the bootstrapped schema.
        try (var connection = mssqlServerContainer.createConnection("");
             var sql = connection.createStatement()) {
            sql.execute("CREATE DATABASE module_source_upgrade");
            connection.setCatalog("module_source_upgrade");
            sql.execute("CREATE TABLE module (id varchar(36) PRIMARY KEY, source varchar(1024) COLLATE Turkish_100_CI_AS)");
            String source = "https://git.example.test/org/" + "İ".repeat(900) + ".git";
            try (var insert = connection.prepareStatement("INSERT INTO module (id, source) VALUES ('test', ?)")) {
                insert.setString(1, source);
                insert.executeUpdate();
            }
            var db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            var migration = new Liquibase("db/changelog/local/changelog-2.35.0-module-normalized-source.xml",
                    new ClassLoaderResourceAccessor(), db);
            migration.update(new Contexts());

            try (var row = sql.executeQuery("SELECT source, normalized_source, DATALENGTH(normalized_source) FROM module")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo(source);
                assertThat(row.getString(2)).isEqualTo(RepoUrlNormalizer.sourceLookupKey(source));
                assertThat(row.getInt(3)).isEqualTo(64);
            }
        }
    }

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

    @Test
    void verifiesAFullPageOfCachedModuleDefaultsOnSqlServer(@Autowired JdbcTemplate jdbc) {
        Organization organization = new Organization();
        organization.setName("org-" + UUID.randomUUID().toString().substring(0, 8));
        String org = organizationRepository.saveAndFlush(organization).getId().toString();
        jdbc.batchUpdate("""
                INSERT INTO module (id, name, organization_id, provider, source, latest_version)
                VALUES (?, ?, ?, 'aws', 'https://example.test/network.git', '2.0.0-rc.1')
                """, java.util.stream.IntStream.range(0, 128)
                .mapToObj(i -> new Object[] { UUID.randomUUID().toString(), "network-" + i, org }).toList());
        jdbc.update("""
                INSERT INTO module_version (id, module_id, version, status, commit_info)
                SELECT NEWID(), id, '1.0.0', CASE WHEN name = 'network-0' THEN 'removed' ELSE 'active' END, 'seed'
                FROM module WHERE organization_id = ?
                """, org);

        entityManager.unwrap(org.hibernate.Session.class).doWork(connection -> {
            try {
                MSSQLDatabase database = new MSSQLDatabase();
                database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
                database.setDefaultSchemaName("dbo");
                new StableModuleLatestMigration().execute(database);
            } catch (CustomChangeException e) {
                throw new AssertionError(e);
            }
        });

        String count = "SELECT COUNT(*) FROM module WHERE organization_id = ? AND latest_version = ?";
        assertThat(jdbc.queryForObject(count, Integer.class, org, "1.0.0")).isEqualTo(127);
        assertThat(jdbc.queryForObject(count, Integer.class, org, "Version pending")).isOne();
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
    void importedPlatformKeyCheckRunsOnSqlServer(@Autowired ProviderVersionRepository versions,
                                                @Autowired JdbcTemplate jdbc) {
        var organization = UUID.randomUUID().toString();
        var provider = UUID.randomUUID();
        var version = UUID.randomUUID().toString();
        jdbc.update("insert into organization(id, name) values (?, ?)", organization, "keys-" + organization.substring(0, 8));
        jdbc.update("""
                insert into provider(id, organization_id, name, registry_namespace, imported)
                values (?, ?, 'example', 'sample', ?)
                """, provider.toString(), organization, true);
        jdbc.update("insert into version(id, version_number, protocols, provider_id) values (?, '1.0.0', '5.0', ?)",
                version, provider.toString());
        Map.of("amd64", "\f", "386", "\u000b", "arm64", "\t public-key").forEach((arch, key) ->
                jdbc.update("""
                        insert into implementation(id, os, arch, filename, download_url, shasums_url, shasums_signature_url,
                            shasum, key_id, trust_signature, source, source_url, ascii_armor, version_id)
                        values (?, 'linux', ?, ?, 'd', 'u', 's', ?, 'k', 't', 's', 'u', ?, ?)
                        """, UUID.randomUUID().toString(), arch, arch + ".zip", "a".repeat(64), key, version));

        assertThat(versions.importedPlatforms(provider)).extracting(ProviderVersionRepository.ImportedPlatform::arch)
                .containsExactly("arm64");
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

    /** Plan and apply at steps 100/200, so step 200 resolves to terraformApply. */
    private static final String RUN_TRIGGER_TCL =
            "ZmxvdzoKICAtIHR5cGU6ICJ0ZXJyYWZvcm1QbGFuIgogICAgc3RlcDogMTAwCiAgICBuYW1lOiAiUGxhbiIKIC"
            + "AtIHR5cGU6ICJ0ZXJyYWZvcm1BcHBseSIKICAgIHN0ZXA6IDIwMAogICAgbmFtZTogIkFwcGx5Ig==";

    /**
     * #4081 on the database that causes it. history.created_date and
     * run_trigger_event.last_attempt_at are SQL Server datetime (1/300s) while Hibernate binds
     * java.util.Date as datetime2, so a sub-second tick written by the application reads back as
     * a different instant. That made the baseline lookup return the job's own history row (no
     * state change, no downstream run) and recordResult's equality match nothing (the event
     * stayed PROCESSING).
     *
     * <p>NOT_SUPPORTED, and the rows are committed by hand: dispatch runs the writer in a
     * REQUIRES_NEW transaction of its own, which could not see fixture rows still held uncommitted
     * by an outer test transaction. Standby keeps the poller from claiming the event first.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void runTriggerEventDispatchesAndRecordsResultOnSqlServer() throws Exception {
        Organization organization = new Organization();
        organization.setName("org-" + UUID.randomUUID().toString().substring(0, 8));

        Workspace source = runTriggerWorkspace(organization, "source");
        Workspace destination = runTriggerWorkspace(organization, "destination");
        destination.setDefaultTemplate("template-default");

        WorkspaceRunTrigger runTrigger = new WorkspaceRunTrigger();
        runTrigger.setSourceWorkspace(source);
        runTrigger.setDestinationWorkspace(destination);
        runTrigger.setOrganization(organization);
        runTrigger.setEnabled(true);

        Job upstream = new Job();
        upstream.setOrganization(organization);
        upstream.setWorkspace(source);
        upstream.setStatus(JobStatus.completed);
        upstream.setTcl(RUN_TRIGGER_TCL);

        Step applyStep = new Step();
        applyStep.setJob(upstream);
        applyStep.setStepNumber(200);
        applyStep.setName("Apply");
        applyStep.setStatus(JobStatus.completed);

        History previous = runTriggerHistory(source, "101", 1, "md5-a", "https://output-1");
        History jobHistory = runTriggerHistory(source, null, 2, "md5-b", "https://output-2");

        RunTriggerEvent event = new RunTriggerEvent();
        event.setId(UUID.randomUUID());
        event.setJob(upstream);
        event.setStatus(RunTriggerEventStatus.PENDING);

        scheduler.standby();
        Job downstream = null;
        try {
            transactionTemplate.executeWithoutResult(status -> {
                organizationRepository.saveAndFlush(organization);
                workspaceRepository.saveAndFlush(source);
                workspaceRepository.saveAndFlush(destination);
                workspaceRunTriggerRepository.saveAndFlush(runTrigger);
                jobRepository.saveAndFlush(upstream);
                stepRepository.saveAndFlush(applyStep);

                jobHistory.setJobReference(String.valueOf(upstream.getId()));
                historyRepository.saveAndFlush(previous);
                historyRepository.saveAndFlush(jobHistory);
                // 60.007s after the first write: stored as the .0066667 tick, read back as .007.
                pinHistoryCreatedDate(previous.getId(), new Timestamp(1_700_000_000_000L));
                pinHistoryCreatedDate(jobHistory.getId(), new Timestamp(1_700_000_060_007L));

                runTriggerEventRepository.saveAndFlush(event);
            });

            // Milliseconds ending in 3 never survive a datetime round trip, so an untruncated
            // claim stamp cannot be matched back by recordResult.
            while (System.currentTimeMillis() % 10 != 3) {
                Thread.onSpinWait();
            }
            runTriggerEventDispatchService.process(event.getId());

            downstream = jobRepository
                    .findFirstByWorkspaceAndTriggeredByJobIdOrderByIdDesc(destination, upstream.getId())
                    .orElse(null);
            assertThat(downstream).isNotNull();

            RunTriggerEvent processed = runTriggerEventRepository.findById(event.getId()).orElseThrow();
            assertThat(processed.getStatus()).isEqualTo(RunTriggerEventStatus.PROCESSED);
            assertThat(processed.getLastAttemptAt().getTime() % 1000).isZero();
        } finally {
            // Undo the scheduling before Quartz restarts, or the dependent runs against a
            // workspace this test is about to delete.
            if (downstream != null) {
                JobKey jobKey = JobKey.jobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + downstream.getId());
                if (scheduler.checkExists(jobKey)) {
                    scheduler.deleteJob(jobKey);
                }
            }
            Job triggered = downstream;
            transactionTemplate.executeWithoutResult(status -> {
                runTriggerEventRepository.delete(event);
                stepRepository.delete(applyStep);
                if (triggered != null) {
                    jobRepository.delete(triggered);
                }
                jobRepository.delete(upstream);
                historyRepository.delete(previous);
                historyRepository.delete(jobHistory);
                workspaceRunTriggerRepository.delete(runTrigger);
                workspaceRepository.delete(source);
                workspaceRepository.delete(destination);
                organizationRepository.delete(organization);
            });
            scheduler.start();
        }
    }

    private Workspace runTriggerWorkspace(Organization organization, String name) {
        Workspace workspace = new Workspace();
        workspace.setName(name + "-" + UUID.randomUUID().toString().substring(0, 8));
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.6.0");
        workspace.setOrganization(organization);
        return workspace;
    }

    private History runTriggerHistory(Workspace workspace, String jobReference, int serial, String md5, String output) {
        History history = new History();
        history.setWorkspace(workspace);
        history.setJobReference(jobReference);
        history.setSerial(serial);
        history.setMd5(md5);
        history.setLineage("lineage-test");
        history.setOutput(output);
        return history;
    }

    /**
     * Native, because created_date is a datetime SQL Server rounds on its own: a Java-side value
     * could not put a row at a specific tick, which is the whole point of the fixture.
     */
    private void pinHistoryCreatedDate(UUID historyId, Timestamp at) {
        entityManager.createNativeQuery("UPDATE history SET created_date = :at WHERE id = :id")
                .setParameter("at", at)
                .setParameter("id", historyId.toString())
                .executeUpdate();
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
