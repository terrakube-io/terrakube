package io.terrakube.api;

import io.terrakube.api.plugin.announcement.PublicAnnouncementCacheService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshPoller;
import io.terrakube.api.plugin.token.login.CliAuthSessionCleanupTask;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsPollingService;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import io.restassured.response.Response;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

// The workspace page includes every job, and Elide reads each job's step, address and policyEvaluation linkage.
// Unbatched, that is one statement per job per collection, so the number of statements must not grow with the jobs.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.quartz.auto-startup=false")
@Import(WorkspaceJobsQueryCountTests.InspectorConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceJobsQueryCountTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private AgentStatementInspector agentStatementInspector;

    @TestConfiguration(proxyBeanMethods = false)
    static class InspectorConfiguration {
        @Bean
        AgentStatementInspector agentStatementInspector() {
            return new AgentStatementInspector();
        }

        @Bean
        HibernatePropertiesCustomizer agentStatementInspectorCustomizer(AgentStatementInspector inspector) {
            return properties -> properties.put("hibernate.session_factory.statement_inspector", inspector);
        }
    }

    static class AgentStatementInspector implements StatementInspector {
        // Workspace lists also load inverse webhooks individually; count agent-related SQL separately.
        private static final Pattern AGENT_TABLE = Pattern.compile("(?i)\\b(?:from|join)\\s+agent\\b");
        private final AtomicLong count = new AtomicLong();
        private volatile boolean recording;

        @Override
        public String inspect(String sql) {
            if (recording && AGENT_TABLE.matcher(sql).find()) {
                count.incrementAndGet();
            }
            return sql;
        }

        void start() {
            count.set(0);
            recording = true;
        }

        long count() {
            return count.get();
        }

        void stop() {
            recording = false;
        }
    }

    // Hibernate statistics are SessionFactory-wide, so this dedicated context must not run background SQL.
    @MockitoBean
    private PublicAnnouncementCacheService publicAnnouncementCacheService;

    @MockitoBean
    private ModuleRefreshPoller moduleRefreshPoller;

    @MockitoBean
    private CliAuthSessionCleanupTask cliAuthSessionCleanupTask;

    @MockitoBean
    private AzDevOpsPollingService azDevOpsPollingService;

    private final List<Workspace> workspaces = new ArrayList<>();

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @AfterEach
    void cleanup() {
        for (Workspace workspace : workspaces) {
            for (Job job : jobRepository.findAllByWorkspaceAndStatusInOrderByIdDesc(workspace, List.of(JobStatus.completed))) {
                stepRepository.deleteAll(stepRepository.findByJobId(job.getId()));
                jobRepository.delete(job);
            }
            workspaceRepository.delete(workspace);
        }
    }

    private Workspace seedWorkspace(int jobs) {
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        Workspace workspace = new Workspace();
        workspace.setName("batch-fetch-" + jobs + "-" + UUID.randomUUID());
        workspace.setSource("empty");
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.14.0");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);
        workspaces.add(workspace);
        for (int i = 0; i < jobs; i++) {
            Job job = new Job();
            job.setOrganization(organization);
            job.setWorkspace(workspace);
            // Finished, so the scheduler leaves it alone while statements are counted.
            job.setStatus(JobStatus.completed);
            job = jobRepository.save(job);
            Step step = new Step();
            step.setJob(job);
            step.setName("terraformPlan");
            step.setStatus(JobStatus.completed);
            step.setStepNumber(100);
            stepRepository.save(step);
        }
        return workspace;
    }

    private long statements(Workspace workspace, int jobs) {
        String token = generatePAT("TERRAKUBE_ADMIN");
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            given()
                    .headers("Authorization", "Bearer " + token)
                    .when()
                    .get("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId() + "?include=job")
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.OK.value())
                    .body("included", hasSize(jobs));
            return statistics.getPrepareStatementCount();
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    void workspaceWithJobsDoesNotGrowWithJobCount() {
        long five = statements(seedWorkspace(5), 5);
        long twenty = statements(seedWorkspace(20), 20);

        assertTrue(twenty - five <= 2, "5 jobs ran " + five + " statements, 20 jobs ran " + twenty);
    }

    @Test
    void workspaceListDoesNotLoadEachInheritedAgentSeparately() {
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        String prefix = "agent-count-" + UUID.randomUUID().toString().substring(0, 8);
        String token = generatePAT("TERRAKUBE_ADMIN");
        String memberToken = generatePAT("TERRAKUBE_DEVELOPERS");
        List<Workspace> seededWorkspaces = new ArrayList<>();
        List<Project> projects = new ArrayList<>();
        List<Agent> agents = new ArrayList<>();
        try {
            long fiveWorkspaces = 0;
            long twentyWorkspaces = 0;
            long fiveProjects = 0;
            long twentyProjects = 0;
            long fiveMemberWorkspaces = 0;
            long twentyMemberWorkspaces = 0;
            long fiveMemberProjects = 0;
            long twentyMemberProjects = 0;
            for (int i = 0; i < 20; i++) {
                Agent agent = new Agent();
                agent.setName(prefix + "-" + i);
                agent.setUrl("http://example.test");
                agent.setOrganization(organization);
                agent = agentRepository.save(agent);
                agents.add(agent);

                Project project = new Project();
                project.setName(prefix + "-" + i);
                project.setOrganization(organization);
                project.setInheritAgent(false);
                project.setDefaultAgent(agent);
                project = projectRepository.save(project);
                projects.add(project);

                Workspace workspace = new Workspace();
                workspace.setName(prefix + "-" + i);
                workspace.setSource("empty");
                workspace.setBranch("remote-content");
                workspace.setTerraformVersion("1.14.0");
                workspace.setOrganization(organization);
                workspace.setProject(project);
                workspace.setInheritAgent(true);
                seededWorkspaces.add(workspaceRepository.save(workspace));
                if (i == 4) {
                    fiveWorkspaces = workspaceListStatements(prefix, token, agents);
                    fiveProjects = projectListStatements(prefix, token, agents);
                    fiveMemberWorkspaces = workspaceListStatements(prefix, memberToken, agents);
                    fiveMemberProjects = projectListStatements(prefix, memberToken, agents);
                } else if (i == 19) {
                    twentyWorkspaces = workspaceListStatements(prefix, token, agents);
                    twentyProjects = projectListStatements(prefix, token, agents);
                    twentyMemberWorkspaces = workspaceListStatements(prefix, memberToken, agents);
                    twentyMemberProjects = projectListStatements(prefix, memberToken, agents);
                }
            }
            assertTrue(fiveWorkspaces > 0 && fiveProjects > 0 && fiveMemberWorkspaces > 0 && fiveMemberProjects > 0,
                    "agent SQL must be captured for both users");
            assertTrue(twentyWorkspaces - fiveWorkspaces <= 2,
                    "5 workspaces ran " + fiveWorkspaces + " agent statements, 20 ran " + twentyWorkspaces);
            assertTrue(twentyProjects - fiveProjects <= 2,
                    "5 projects ran " + fiveProjects + " agent statements, 20 ran " + twentyProjects);
            assertTrue(twentyMemberWorkspaces - fiveMemberWorkspaces <= 2,
                    "5 member workspaces ran " + fiveMemberWorkspaces + " agent statements, 20 ran "
                            + twentyMemberWorkspaces);
            assertTrue(twentyMemberProjects - fiveMemberProjects <= 2,
                    "5 member projects ran " + fiveMemberProjects + " agent statements, 20 ran "
                            + twentyMemberProjects);
            agentStatementInspector.start();
            try {
                for (Agent agent : agents) {
                    agentRepository.findById(agent.getId()).orElseThrow();
                }
                assertTrue(agentStatementInspector.count() >= agents.size(),
                        "the inspector must detect one agent query per lookup");
            } finally {
                agentStatementInspector.stop();
            }
        } finally {
            workspaceRepository.deleteAll(seededWorkspaces);
            projectRepository.deleteAll(projects);
            agentRepository.deleteAll(agents);
        }
    }

    @Test
    void organizationListDoesNotLoadEachDefaultAgentSeparately() {
        String prefix = "agent-org-count-" + UUID.randomUUID().toString().substring(0, 8);
        String token = generatePAT("TERRAKUBE_ADMIN");
        List<Organization> organizations = new ArrayList<>();
        List<Agent> agents = new ArrayList<>();
        try {
            long five = 0;
            long twenty = 0;
            for (int i = 0; i < 20; i++) {
                Organization organization = new Organization();
                organization.setName(prefix + "-" + i);
                organization = organizationRepository.save(organization);
                organizations.add(organization);
                Agent agent = new Agent();
                agent.setName(prefix + "-" + i);
                agent.setUrl("http://example.test");
                agent.setOrganization(organization);
                agent = agentRepository.save(agent);
                agents.add(agent);
                organization.setDefaultAgent(agent);
                organizationRepository.save(organization);
                if (i == 4) {
                    five = organizationListStatements(prefix, token, agents);
                } else if (i == 19) {
                    twenty = organizationListStatements(prefix, token, agents);
                }
            }
            assertTrue(five > 0, "agent SQL must be captured");
            assertTrue(twenty - five <= 2,
                    "5 organizations ran " + five + " agent statements, 20 ran " + twenty);
        } finally {
            for (Organization organization : organizations) {
                organization.setDefaultAgent(null);
                organizationRepository.save(organization);
            }
            agentRepository.deleteAll(agents);
            organizationRepository.deleteAll(organizations);
        }
    }

    private long organizationListStatements(String prefix, String token, List<Agent> agents) {
        agentStatementInspector.start();
        try {
            Response response = given()
                    .headers("Authorization", "Bearer " + token)
                    .get("/api/v1/organization?filter[organization]=name==" + prefix + "*&include=defaultAgent")
                    .then().log().ifValidationFails().statusCode(HttpStatus.OK.value())
                    .body("data", hasSize(agents.size()))
                    .body("included.id", hasItems(
                            agents.stream().map(agent -> agent.getId().toString()).toArray(String[]::new)))
                    .extract().response();
            assertAgentRelationships(response, agents);
            return agentStatementInspector.count();
        } finally {
            agentStatementInspector.stop();
        }
    }

    private long projectListStatements(String prefix, String token, List<Agent> agents) {
        agentStatementInspector.start();
        try {
            Response response = given()
                    .headers("Authorization", "Bearer " + token)
                    .get("/api/v1/organization/" + ORGANIZATION_ID + "/project"
                            + "?filter[project]=name==" + prefix + "*&include=defaultAgent")
                    .then().log().ifValidationFails().statusCode(HttpStatus.OK.value())
                    .body("data", hasSize(agents.size()))
                    .body("included.id", hasItems(
                            agents.stream().map(agent -> agent.getId().toString()).toArray(String[]::new)))
                    .extract().response();
            assertAgentRelationships(response, agents);
            return agentStatementInspector.count();
        } finally {
            agentStatementInspector.stop();
        }
    }

    private long workspaceListStatements(String prefix, String token, List<Agent> agents) {
        agentStatementInspector.start();
        try {
            Response response = given()
                    .headers("Authorization", "Bearer " + token)
                    .get("/api/v1/organization/" + ORGANIZATION_ID + "/workspace"
                            + "?filter[workspace]=name==" + prefix + "*&fields[workspace]=name,effectiveAgentId")
                    .then().log().ifValidationFails().statusCode(HttpStatus.OK.value())
                    .body("data", hasSize(agents.size()))
                    .body("data.attributes.effectiveAgentId", hasItems(
                            agents.stream().map(agent -> agent.getId().toString()).toArray(String[]::new)))
                    .extract().response();
            for (Agent agent : agents) {
                assertEquals(agent.getId().toString(), response.jsonPath().getString(
                        "data.find { it.attributes.name == '" + agent.getName() + "' }.attributes.effectiveAgentId"));
            }
            return agentStatementInspector.count();
        } finally {
            agentStatementInspector.stop();
        }
    }

    private void assertAgentRelationships(Response response, List<Agent> agents) {
        for (Agent agent : agents) {
            assertEquals(agent.getId().toString(), response.jsonPath().getString(
                    "data.find { it.attributes.name == '" + agent.getName() + "' }.relationships.defaultAgent.data.id"));
        }
    }

    @Test
    void batchFetchSizeDefaultsToOneHundred() {
        int size = entityManagerFactory.unwrap(SessionFactoryImplementor.class)
                .getSessionFactoryOptions()
                .getDefaultBatchFetchSize();

        assertEquals(100, size);
    }
}
