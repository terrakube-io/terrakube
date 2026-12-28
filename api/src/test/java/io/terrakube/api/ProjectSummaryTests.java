package io.terrakube.api;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.policy.PolicyComplianceStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;

// The project summary roll-up is computed from workspace rows, so the tests seed workspaces directly and read the
// result back through the same Elide endpoints the UI uses.
class ProjectSummaryTests extends ServerApplicationTests {

    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String PROJECT_ONLY_TEAM = "HEALTH_PROJECT_TEAM";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private final List<String> webhookIds = new ArrayList<>();
    private final List<Project> projects = new ArrayList<>();
    private Project busy;
    private Project quiet;
    private Project empty;

    @BeforeEach
    void seedProjects() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        busy = project("health-busy");
        quiet = project("health-quiet");
        empty = project("health-empty");

        workspace(busy, "b1", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
        workspace(busy, "b2", JobStatus.noChanges, PolicyComplianceStatus.UNKNOWN, false);
        workspace(busy, "b3", JobStatus.failed, PolicyComplianceStatus.COMPLIANT, false);
        workspace(busy, "b4", JobStatus.waitingApproval, PolicyComplianceStatus.NON_COMPLIANT, false);
        workspace(busy, "b5", JobStatus.running, PolicyComplianceStatus.COMPLIANT, true);
        workspace(busy, "b6", JobStatus.queue, PolicyComplianceStatus.COMPLIANT, false);
        workspace(busy, "b7", JobStatus.NeverExecuted, PolicyComplianceStatus.UNKNOWN, false);
        workspace(busy, "b8-deleted", JobStatus.failed, PolicyComplianceStatus.NON_COMPLIANT, false, true);

        workspace(quiet, "q1", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
        // A locked workspace is deliberate, so it is counted separately and does not need attention.
        workspace(quiet, "q2", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, true);
    }

    @AfterEach
    void removeProjects() {
        webhookIds.forEach(id -> jdbcTemplate.update("delete from webhook where id = ?", id));
        // Workspaces are soft-deleted, so detach them before removing the projects they point at. Plain SQL avoids
        // optimistic locking clashes with background updates and with the detached entities this test mutates.
        for (Project project : projects) {
            String id = project.getId().toString();
            jdbcTemplate.update("update workspace set project_id = null, deleted = true where project_id = ?", id);
            jdbcTemplate.update("delete from project_access where project_id = ?", id);
            jdbcTemplate.update("delete from project where id = ?", id);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void projectAndInboxPagesAvoidPerRowQueries(boolean withWebhooks) {
        for (int i = 0; i < 50; i++) {
            Project project = project("scale-" + i);
            ProjectAccess access = new ProjectAccess();
            access.setName(PROJECT_ONLY_TEAM);
            access.setRole("read");
            access.setProject(project);
            project.getProjectAccess().add(access);
            projectRepository.save(project);
            Workspace row = workspace(project, "scale-" + i, JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
            jdbcTemplate.update("update workspace set drift_status = 'drifted' where id = ?", row.getId().toString());
            if (withWebhooks) {
                String webhookId = UUID.randomUUID().toString();
                jdbcTemplate.update("insert into webhook (id, workspace_id, remote_hook_id, migrated_v2) values (?, ?, ?, ?)",
                        webhookId, row.getId().toString(), "scale-hook-" + i, false);
                webhookIds.add(webhookId);
            }
        }
        String token = generatePAT(PROJECT_ONLY_TEAM);
        // Compare the same request at two sizes. Allow a few extra batches, never one read per row.
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            for (String field : List.of("projectSummary", "workspace")) {
                boolean projectsPage = field.equals("projectSummary");
                int size = projectsPage ? 50 : 25;
                String query = projectsPage
                        ? summaryQuery("name=ini=*scale-*", "+name", size, 0, "id name workspaceCount teamCount driftedCount")
                        : "{ organization(ids: [\"" + ORG + "\"]) { edges { node { "
                        + "workspace(first: " + size + ", after: \"0\", sort: \"+driftFirstSeen,+name\", "
                        + "filter: \"driftStatus=='drifted';name=ini=*health-scale-*\") { "
                        + "edges { node { id name project { edges { node { name ownerTeam } } } } } "
                        + "pageInfo { totalRecords } } } } } }";
                String small = query.replace("first: " + size, "first: 1");
                pageStatements(token, field, small, 1, stats);
                long single = pageStatements(token, field, small, 1, stats);
                long full = pageStatements(token, field, query, size, stats);
                System.out.printf("PAGE_SQL field=%s webhooks=%s single=%d rows=%d full=%d%n",
                        field, withWebhooks, single, size, full);
                org.junit.jupiter.api.Assertions.assertTrue(full <= single + 8,
                        field + " SQL statements grew from " + single + " to " + full);
            }
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }

    private long pageStatements(String token, String field, String query, int size, Statistics stats) {
        long before = stats.getPrepareStatementCount();
        given().headers("Authorization", "Bearer " + token)
                .contentType("application/json").body(Map.of("query", query))
                .post("/graphql/api/v1").then().log().ifValidationFails()
                .statusCode(200).body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node." + field)
                .body("edges.size()", is(size)).body("pageInfo.totalRecords", is(50));
        return stats.getPrepareStatementCount() - before;
    }

    @Test
    void aWorkspaceWithNoRecordedStatusCountsAsNeverRun() {
        Project legacy = project("health-legacy");
        Workspace old = workspace(legacy, "l1", JobStatus.completed, PolicyComplianceStatus.UNKNOWN, false);
        jdbcTemplate.update("update workspace set last_job_status = null where id = ?", old.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-legacy", null, 10, "workspaceCount neverRunCount completedCount"));

        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("workspaceCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("neverRunCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("completedCount")).intValue());
    }

    @Test
    void summaryCountsCliWorkspacesOnLocalExecutionThatNeverRanApartFromOtherNeverRunOnes() {
        // b7 never ran. On local execution with no repository it never will, so it has no run status to show.
        jdbcTemplate.update("update workspace set execution_mode = 'local' where project_id = ? and name like 'health-b7-%'",
                busy.getId().toString());
        // A local workspace that did run (b1) is not counted, and neither is a remote one that never ran.
        jdbcTemplate.update("update workspace set execution_mode = 'local' where project_id = ? and name like 'health-b1-%'",
                busy.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-busy", null, 10,
                "neverRunCount noRunStatusCount"));

        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("neverRunCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("noRunStatusCount")).intValue());

        // The same workspace on remote execution can still be run, so it is only never run.
        jdbcTemplate.update("update workspace set execution_mode = 'remote' where project_id = ? and name like 'health-b7-%'",
                busy.getId().toString());
        Map<String, Object> remote = firstNode(summaries("name==health-busy", null, 10,
                "neverRunCount noRunStatusCount"));
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) remote.get("neverRunCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) remote.get("noRunStatusCount")).intValue());
    }

    @Test
    void aCliWorkspaceThatAppliedOnceIsStillCliDrivenAfterItsSourceBecameTheConfigurationVersion() {
        // The first remote apply of a CLI workspace replaces its source with the address of the configuration version.
        jdbcTemplate.update("update workspace set source = ? where project_id = ? and name like 'health-b1-%'",
                "https://terrakube.example/remote/tfe/v2/configuration-versions/7/terraformContent.tar.gz",
                busy.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-busy", null, 10,
                "workspaceCount cliDrivenCount vcsDrivenCount"));

        org.junit.jupiter.api.Assertions.assertEquals(7, ((Number) node.get("cliDrivenCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("vcsDrivenCount")).intValue());
    }

    @Test
    void summarySeparatesCliDrivenFromRepositoryDrivenWorkspaces() {
        // Every seeded workspace is CLI driven (no repository); give two of the live ones a repository.
        jdbcTemplate.update("update workspace set source = 'https://example.com/r.git', branch = 'main' "
                + "where project_id = ? and (name like 'health-b1-%' or name like 'health-b2-%')", busy.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-busy", null, 10,
                "workspaceCount cliDrivenCount vcsDrivenCount"));

        org.junit.jupiter.api.Assertions.assertEquals(7, ((Number) node.get("workspaceCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(5, ((Number) node.get("cliDrivenCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) node.get("vcsDrivenCount")).intValue());

        Map<String, Object> none = firstNode(summaries("name==health-empty", null, 10,
                "workspaceCount cliDrivenCount vcsDrivenCount"));
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) none.get("cliDrivenCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) none.get("vcsDrivenCount")).intValue());
    }

    @Test
    void summaryCountsWorkspacesByStatusAndIgnoresDeletedOnes() {
        Map<String, Object> node = firstNode(summaries("name==health-busy", null, 10,
                "workspaceCount completedCount failedCount runningCount queuedCount waitingApprovalCount "
                        + "neverRunCount nonCompliantCount lockedCount attentionCount teamCount lastRunAt"));

        org.junit.jupiter.api.Assertions.assertEquals(7, ((Number) node.get("workspaceCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) node.get("completedCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("failedCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("runningCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("queuedCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("waitingApprovalCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("neverRunCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("nonCompliantCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("lockedCount")).intValue());
        // failed + waiting approval; the non-compliant workspace is the same one that waits for approval, and the
        // locked workspace is deliberate so it does not need attention.
        org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) node.get("attentionCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("teamCount")).intValue());
        org.junit.jupiter.api.Assertions.assertNotNull(node.get("lastRunAt"));
    }

    @Test
    void summaryReportsPolicyRollupAndHowLongTheOldestJobHasBeenQueued() {
        Workspace queuedWorkspace = workspace(quiet, "queued-job", JobStatus.pending, PolicyComplianceStatus.EXEMPTED, false);
        io.terrakube.api.rs.job.Job job = new io.terrakube.api.rs.job.Job();
        job.setStatus(JobStatus.pending);
        job.setOrganization(queuedWorkspace.getOrganization());
        job.setWorkspace(queuedWorkspace);
        job = jobRepository.saveAndFlush(job);
        try {
            Map<String, Object> quietNode = firstNode(summaries("name==health-quiet", null, 10, "compliantCount exemptedCount queuedSince queuedJobCount"));
            org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) quietNode.get("compliantCount")).intValue());
            org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) quietNode.get("exemptedCount")).intValue());
            org.junit.jupiter.api.Assertions.assertNotNull(quietNode.get("queuedSince"));
            org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) quietNode.get("queuedJobCount")).intValue());

            Map<String, Object> busyNode = firstNode(summaries("name==health-busy", null, 10, "compliantCount queuedSince queuedJobCount"));
            org.junit.jupiter.api.Assertions.assertEquals(4, ((Number) busyNode.get("compliantCount")).intValue());
            org.junit.jupiter.api.Assertions.assertNull(busyNode.get("queuedSince"));
            org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) busyNode.get("queuedJobCount")).intValue());
        } finally {
            jdbcTemplate.update("delete from job where id = ?", job.getId());
        }
    }

    @Test
    void policyRollupSeparatesHardFromSoftMandatoryViolations() {
        Project policy = project("health-policy");
        Workspace hard = workspace(policy, "hard", JobStatus.completed, PolicyComplianceStatus.NON_COMPLIANT, false);
        Workspace soft = workspace(policy, "soft", JobStatus.completed, PolicyComplianceStatus.NON_COMPLIANT, false);
        Workspace both = workspace(policy, "both", JobStatus.completed, PolicyComplianceStatus.NON_COMPLIANT, false);
        Workspace clean = workspace(policy, "clean", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
        // Legacy rows have no counts at all: they stay non-compliant but are neither hard nor soft.
        workspace(policy, "legacy", JobStatus.completed, PolicyComplianceStatus.NON_COMPLIANT, false);
        jdbcTemplate.update("update workspace set policy_hard_violations = 2, policy_soft_violations = 0 where id = ?", hard.getId().toString());
        jdbcTemplate.update("update workspace set policy_hard_violations = 0, policy_soft_violations = 1 where id = ?", soft.getId().toString());
        jdbcTemplate.update("update workspace set policy_hard_violations = 1, policy_soft_violations = 3 where id = ?", both.getId().toString());
        jdbcTemplate.update("update workspace set policy_hard_violations = 0, policy_soft_violations = 0 where id = ?", clean.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-policy", null, 10,
                "nonCompliantCount hardViolationCount softViolationCount"));

        org.junit.jupiter.api.Assertions.assertEquals(4, ((Number) node.get("nonCompliantCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) node.get("hardViolationCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("softViolationCount")).intValue());
    }

    @Test
    void summaryCarriesTheTeamThatOwnsTheProject() {
        jdbcTemplate.update("update project set owner_team = ? where id = ?", "payments-devs", quiet.getId().toString());

        Map<String, Object> owned = firstNode(summaries("name==health-quiet", null, 10, "ownerTeam"));
        Map<String, Object> unowned = firstNode(summaries("name==health-empty", null, 10, "ownerTeam"));

        org.junit.jupiter.api.Assertions.assertEquals("payments-devs", owned.get("ownerTeam"));
        org.junit.jupiter.api.Assertions.assertNull(unowned.get("ownerTeam"));
    }

    @Test
    void projectWithoutWorkspacesReportsZeroes() {
        Map<String, Object> node = firstNode(summaries("name==health-empty", null, 10,
                "workspaceCount attentionCount lockedCount"));

        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("workspaceCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("attentionCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(0, ((Number) node.get("lockedCount")).intValue());
    }

    @Test
    void summariesSortByAttentionAndFilterByWorkspaceCountWithAccurateTotals() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", "-attentionCount,+name", 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.node.name", org.hamcrest.Matchers.contains("health-busy", "health-empty", "health-quiet"))
                .body("pageInfo.totalRecords", is(3));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*;workspaceCount==0", null, 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.node.name", org.hamcrest.Matchers.contains("health-empty"))
                .body("pageInfo.totalRecords", is(1));
    }

    @Test
    void sortingByHasRunFirstPutsProjectsThatNeverRanLastWhicheverWayTheDateIsOrdered() {
        // Where a null sorts is up to the database, so the list sorts by hasRun first to get the same order everywhere.
        for (String sort : new String[]{"-hasRun,-lastRunAt,+name", "-hasRun,+lastRunAt,+name"}) {
            summaries("name=ini=*health-*", sort, 10, "name hasRun")
                    .rootPath("data.organization.edges[0].node.projectSummary")
                    .body("edges.node.name[2]", is("health-empty"))
                    .body("edges.node.hasRun[2]", is(0))
                    .body("edges.node.hasRun[0]", is(1))
                    .body("edges.node.hasRun[1]", is(1));
        }
    }

    @Test
    void pagingReturnsTheRequestedWindowAndTotal() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", "+name", 1, 1, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.node.name", org.hamcrest.Matchers.contains("health-empty"))
                .body("pageInfo.totalRecords", is(3))
                .body("pageInfo.hasNextPage", is(true));
    }

    @Test
    void projectAccessOnlyCallerSeesOnlyTheirProjectAndItsTeamCount() {
        ProjectAccess access = new ProjectAccess();
        access.setName(PROJECT_ONLY_TEAM);
        access.setRole("read");
        access.setProject(quiet);
        quiet.getProjectAccess().add(access);
        projectRepository.save(quiet);

        given()
                .headers("Authorization", "Bearer " + generatePAT(PROJECT_ONLY_TEAM))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", "+name", 10, 0, "name workspaceCount teamCount")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.size()", is(1))
                .body("edges[0].node.name", is("health-quiet"))
                .body("edges[0].node.workspaceCount", is(2))
                .body("edges[0].node.teamCount", is(1))
                .body("pageInfo.totalRecords", is(1));
    }

    // The "My projects" chip filters on the caller's own teams. A caller whose only way into a project is a read, plan or
    // write grant cannot read project access in general, so this must work through the rule that lets a caller read
    // the rows of teams they are in, and the page and its count must agree.
    @Test
    void theMyProjectsFilterWorksForACallerWhoOnlyHasAProjectGrant() {
        ProjectAccess access = new ProjectAccess();
        access.setName(PROJECT_ONLY_TEAM);
        access.setRole("read");
        access.setProject(quiet);
        quiet.getProjectAccess().add(access);
        projectRepository.save(quiet);

        given()
                .headers("Authorization", "Bearer " + generatePAT(PROJECT_ONLY_TEAM))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*;projectAccess.name=in=('" + PROJECT_ONLY_TEAM + "')",
                        "+name", 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.size()", is(1))
                .body("edges[0].node.name", is("health-quiet"))
                .body("pageInfo.totalRecords", is(1));
    }

    @Test
    void anotherTeamNameInTheMyProjectsFilterMatchesNothingAndRevealsNothing() {
        ProjectAccess access = new ProjectAccess();
        access.setName(PROJECT_ONLY_TEAM);
        access.setRole("read");
        access.setProject(quiet);
        quiet.getProjectAccess().add(access);
        projectRepository.save(quiet);

        given()
                .headers("Authorization", "Bearer " + generatePAT(PROJECT_ONLY_TEAM))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*;projectAccess.name=in=('SOME_OTHER_TEAM')",
                        "+name", 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("edges.size()", is(0))
                .body("pageInfo.totalRecords", is(0));
    }

    @Test
    void callerWithoutAccessSeesNoSummaries() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("NOT_A_TEAM"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", null, 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                // The caller cannot even read the organization, so nothing about its projects is returned.
                .body(not(org.hamcrest.Matchers.containsString("health-")));
    }

    @Test
    void superuserSeesEveryProjectOfTheOrganization() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", "+name", 10, 0, "name workspaceCount")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("$", not(hasKey("errors")))
                .rootPath("data.organization.edges[0].node.projectSummary")
                .body("pageInfo.totalRecords", is(3))
                .body("edges.node.name", org.hamcrest.Matchers.contains("health-busy", "health-empty", "health-quiet"));
    }

    @Test
    void anInternalServiceTokenIsNotGivenTheSummariesOfAnOrganization() {
        given()
                .headers("Authorization", "Bearer " + generateExecutorToken())
                .contentType("application/json")
                .body(Map.of("query", summaryQuery("name=ini=*health-*", null, 10, 0, "name")))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body(not(org.hamcrest.Matchers.containsString("health-")));
    }

    @Test
    void aSingleSummaryCanBeReadByIdByAMemberAndNotByAStranger() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/project_summary/" + quiet.getId())
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.name", is("health-quiet"))
                .body("data.attributes.workspaceCount", is(2));

        given()
                .headers("Authorization", "Bearer " + generatePAT("NOT_A_TEAM"))
                .when()
                .get("/api/v1/project_summary/" + quiet.getId())
                .then()
                .log()
                .ifValidationFails()
                .body(not(org.hamcrest.Matchers.containsString("health-quiet")));
    }

    @Test
    void summaryCannotBeCreatedChangedOrDeletedThroughTheApi() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"project_summary\",\"attributes\":{\"name\":\"nope\"}}}")
                .when()
                .post("/api/v1/project_summary")
                .then()
                .statusCode(org.hamcrest.Matchers.anyOf(is(HttpStatus.FORBIDDEN.value()), is(HttpStatus.BAD_REQUEST.value())));
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/project_summary/" + quiet.getId())
                .then()
                .statusCode(org.hamcrest.Matchers.anyOf(is(HttpStatus.FORBIDDEN.value()), is(HttpStatus.BAD_REQUEST.value())));
    }



    @Test
    void attentionFilterSentByTheProjectsPageMatchesOnlyProjectsThatNeedAttention() {
        io.restassured.response.ValidatableResponse response = summaries("name=ini=*health-*;attentionCount=gt=0", "+name", 10, "name");

        response.body("data.organization.edges[0].node.projectSummary.edges.size()", is(1))
                .body("data.organization.edges[0].node.projectSummary.edges[0].node.name", is("health-busy"));
    }

    @Test
    void attentionWorkspaceFilterSentByTheOverviewFindsFailedWaitingAndNonCompliantWorkspaces() {
        String filter = "project.id=='" + busy.getId() + "';(lastJobStatus=in=('failed','waitingApproval'),"
                + "policyComplianceStatus=='NON_COMPLIANT')";
        String query = "{ organization(ids: [\"" + ORG + "\"]) { edges { node { workspace(first: 5, after: \"0\", "
                + "sort: \"-lastJobDate\", filter: \"" + filter.replace("\"", "\\\"") + "\") { edges { node { name } } } } } } }";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query))
                .when()
                .post("/graphql/api/v1")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", not(hasKey("errors")))
                .body("data.organization.edges[0].node.workspace.edges.size()", is(2));
    }

    @Test
    void summaryCountsDriftedWorkspacesAndIncludesThemInAttention() {
        Project driftProject = project("health-drift");
        Workspace drifted = workspace(driftProject, "drifted", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
        Workspace clean = workspace(driftProject, "clean", JobStatus.completed, PolicyComplianceStatus.COMPLIANT, false);
        jdbcTemplate.update("update workspace set drift_status = 'drifted' where id = ?", drifted.getId().toString());
        jdbcTemplate.update("update workspace set drift_status = 'clean' where id = ?", clean.getId().toString());

        Map<String, Object> node = firstNode(summaries("name==health-drift", null, 10,
                "workspaceCount driftedCount attentionCount"));

        org.junit.jupiter.api.Assertions.assertEquals(2, ((Number) node.get("workspaceCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("driftedCount")).intValue());
        org.junit.jupiter.api.Assertions.assertEquals(1, ((Number) node.get("attentionCount")).intValue());
    }

    private String summaryQuery(String filter, String sort, int first, int offset, String fields) {
        return "{ organization(ids: [\"" + ORG + "\"]) { edges { node { projectSummary(filter: \"" + filter + "\""
                + (sort == null ? "" : ", sort: \"" + sort + "\"") + ", first: " + first + ", after: \"" + offset + "\") { "
                + "edges { node { " + fields + " } } pageInfo { totalRecords hasNextPage } } } } } }";
    }

    private io.restassured.response.ValidatableResponse summaries(String filter, String sort, int first, String fields) {
        return given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", summaryQuery(filter, sort, first, 0, fields)))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", not(hasKey("errors")));
    }

    private Map<String, Object> firstNode(io.restassured.response.ValidatableResponse response) {
        return response.extract().path("data.organization.edges[0].node.projectSummary.edges[0].node");
    }

    private Project project(String name) {
        Organization organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        Project project = new Project();
        project.setName(name);
        project.setOrganization(organization);
        project = projectRepository.save(project);
        projects.add(project);
        return project;
    }

    private Workspace workspace(Project project, String name, JobStatus status, PolicyComplianceStatus policy, boolean locked) {
        return workspace(project, name, status, policy, locked, false);
    }

    private Workspace workspace(Project project, String name, JobStatus status, PolicyComplianceStatus policy,
                                boolean locked, boolean deleted) {
        Workspace workspace = new Workspace();
        workspace.setName("health-" + name + "-" + UUID.randomUUID());
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.14.0");
        workspace.setOrganization(project.getOrganization());
        workspace.setProject(project);
        workspace.setLastJobStatus(status);
        workspace.setPolicyComplianceStatus(policy);
        workspace.setLocked(locked);
        workspace.setDeleted(deleted);
        workspace.setLastJobDate(new Date());
        workspace = workspaceRepository.save(workspace);
        return workspace;
    }
}
