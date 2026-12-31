package io.terrakube.api.plugin.init;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.security.audit.dex.DexAuditorAwareImpl;
import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullAssignment;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig(WorkspaceStatusStartupTest.Config.class)
@TestPropertySource(properties = {
        "spring.liquibase.change-log=classpath:/db/changelog/changelog.xml", "spring.jpa.open-in-view=false"
})
class WorkspaceStatusStartupTest {

    @TestConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration({HibernateJpaAutoConfiguration.class, LiquibaseAutoConfiguration.class})
    @EntityScan(basePackageClasses = {Organization.class, PullAssignment.class})
    @EnableTransactionManagement
    @EnableJpaAuditing(auditorAwareRef = "auditorProvider")
    @EnableJpaRepositories(basePackageClasses = WorkspaceRepository.class,
            includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {WorkspaceRepository.class, OrganizationRepository.class, JobRepository.class}))
    @Import({InitWorkspaceStatus.class, ObjectMapper.class})
    static class Config {
        @Bean
        DataSource dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        }

        @Bean
        AuditorAware<String> auditorProvider() {
            return new DexAuditorAwareImpl();
        }

        @Bean
        WorkspaceJobStatusService workspaceJobStatusService(JobRepository jobs, WorkspaceRepository workspaces) {
            return new WorkspaceJobStatusService(jobs, workspaces);
        }
    }

    private static final Timestamp PREVIOUS = Timestamp.valueOf("2025-01-01 10:00:00");
    private static final Timestamp WAITING = Timestamp.valueOf("2025-02-01 10:00:00");
    private static final Timestamp QUEUED = Timestamp.valueOf("2025-02-03 10:00:00");

    @Autowired InitWorkspaceStatus initializer;
    @Autowired EntityManagerFactory emf;
    @Autowired WorkspaceRepository workspaces;
    @Autowired OrganizationRepository organizations;

    private final JdbcTemplate jdbc;

    @Autowired
    WorkspaceStatusStartupTest(DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void reconcilesEmptyWorkspacesWithoutLoadingEachOneAndKeepsQueuePrecedence() {
        String active = organization(false);
        String disabled = organization(true);
        String untouched = workspace(active, "NeverExecuted", false);
        String missing = workspace(active, null, false);
        String undated = workspace(active, "failed", false);
        jdbc.update("update workspace set last_job_date = null where id = ?", undated);
        String hidden = workspace(active, "completed", true);
        String inactive = workspace(disabled, "completed", false);
        String purged = workspace(active, "failed", false);
        job(active, purged, "failed", PREVIOUS, true);
        String queued = workspace(active, "pending", false);
        job(active, queued, "waitingApproval", WAITING, false);
        job(active, queued, "pending", QUEUED, false);
        String finished = workspace(active, "completed", false);
        job(active, finished, "completed", PREVIOUS, false);
        job(active, finished, "failed", QUEUED, true);
        for (int i = 0; i < 50; i++) {
            workspace(active, "completed", false);
        }

        var stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        initializer.initWorkspaceStatus();
        long statements = stats.getPrepareStatementCount();
        assertTrue(statements > 0 && statements < 50, () -> "expected fewer statements than empty workspaces, got " + statements);
        assertEquals(53, jdbc.queryForObject("""
                select count(*) from workspace where last_job_status = 'NeverExecuted'
                   and updated_by = 'Internal' and updated_date is not null
                """, Integer.class));
        check(untouched, "NeverExecuted", PREVIOUS, "fixture");
        check(missing, "NeverExecuted", PREVIOUS, "Internal");
        check(undated, "NeverExecuted", null, "Internal");
        check(purged, "NeverExecuted", PREVIOUS, "Internal");
        check(hidden, "completed", PREVIOUS, "fixture");
        check(inactive, "completed", PREVIOUS, "fixture");
        check(queued, "waitingApproval", WAITING, "Internal");
        check(finished, "completed", PREVIOUS, "fixture");
        Timestamp stamp = jdbc.queryForObject("select updated_date from workspace where id = ?", Timestamp.class, purged);
        initializer.initWorkspaceStatus();
        assertEquals(stamp, jdbc.queryForObject("select updated_date from workspace where id = ?", Timestamp.class, purged));
    }

    @Test
    @Transactional
    void retainedJobAddedBetweenSelectionAndCorrectionIsRespected() {
        String id = organization(false);
        String workspace = workspace(id, "running", false);
        var organization = organizations.getReferenceById(UUID.fromString(id));
        assertTrue(workspaces.findWorkspacesWithJobs(organization).isEmpty());
        job(id, workspace, "running", WAITING, false);
        assertEquals(0, workspaces.resetStatusForWorkspacesWithoutJobs(organization));
        check(workspace, "running", PREVIOUS, "fixture");
    }

    private String organization(boolean disabled) {
        String id = UUID.randomUUID().toString();
        jdbc.update("insert into organization (id, name, description, disabled) values (?, ?, 'test', ?)",
                id, "org-" + id.substring(0, 24), disabled);
        return id;
    }

    private String workspace(String org, String status, boolean deleted) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                insert into workspace (id, name, description, source, branch, terraform_version,
                                       organization_id, last_job_status, last_job_date, updated_by, deleted)
                values (?, ?, 'test', 'local', 'main', '1.2.5', ?, ?, ?, 'fixture', ?)
                """, id, "w-" + id.substring(0, 24), org, status, PREVIOUS, deleted);
        return id;
    }

    private void job(String org, String workspace, String status, Timestamp changed, boolean deleted) {
        jdbc.update("""
                insert into job (refresh, plan_changes, refresh_only, auto_apply, pr_apply_enabled,
                                 status, workspace_id, organization_id, deleted, created_date, updated_date)
                values (true, true, false, false, false, ?, ?, ?, ?, ?, ?)
                """, status, workspace, org, deleted, changed, changed);
    }

    private void check(String workspace, String status, Timestamp date, String actor) {
        var row = jdbc.queryForMap("select last_job_status, last_job_date, updated_by from workspace where id = ?", workspace);
        assertEquals(status, row.get("last_job_status"));
        assertEquals(date, row.get("last_job_date"));
        assertEquals(actor, row.get("updated_by"));
    }
}
