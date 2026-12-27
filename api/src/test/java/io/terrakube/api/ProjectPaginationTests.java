package io.terrakube.api;

import com.yahoo.elide.RefreshableElide;
import com.yahoo.elide.core.pagination.PaginationImpl;
import com.yahoo.elide.core.type.ClassType;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.collection.Collection;
import io.terrakube.api.rs.collection.Reference;
import io.terrakube.api.rs.collection.item.Item;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.policy.PolicyAttachment;
import io.terrakube.api.rs.policy.PolicyExemption;
import io.terrakube.api.rs.policy.PolicySet;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.project.tag.ProjectTag;
import io.terrakube.api.rs.workspace.parameters.Variable;

import jakarta.persistence.EntityManagerFactory;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

// Project reads are filtered in SQL (ProjectReadFilter), so clients can page, sort and search explicitly.
// The 10,000 default page size keeps callers that read without paging working.
class ProjectPaginationTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String PROJECT_ONLY_TEAM = "PROJECT_TEAM_MEMBER";
    private static final int SEEDED_PROJECTS = 501;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private List<Project> seeded = new ArrayList<>();

    @Autowired
    private RefreshableElide elide;

    @Test
    void implicitPageSizesMatchProjectQueryClient() {
        var settings = elide.getElide().getElideSettings();
        for (Class<?> type : List.of(Collection.class, Item.class, Reference.class, PolicySet.class,
                PolicyAttachment.class, PolicyExemption.class, Globalvar.class, Variable.class)) {
            assertEquals(500, PaginationImpl.getDefaultPagination(ClassType.of(type), settings).getLimit(), type.getName());
        }
        assertEquals(10000, PaginationImpl.getDefaultPagination(ClassType.of(ProjectTag.class), settings).getLimit());
    }

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        List<Project> projects = new ArrayList<>(SEEDED_PROJECTS);
        for (int i = 0; i < SEEDED_PROJECTS; i++) {
            Project project = new Project();
            project.setName(String.format("pagination-3783-%04d", i));
            project.setDescription("Project pagination regression");
            project.setOrganization(organization);
            ProjectAccess access = new ProjectAccess();
            access.setName(PROJECT_ONLY_TEAM);
            access.setRole("read");
            access.setProject(project);
            project.getProjectAccess().add(access);
            projects.add(project);
        }
        seeded = projectRepository.saveAll(projects);
    }

    @AfterEach
    void cleanupProjects() {
        projectRepository.deleteAll(seeded);
    }

    @Test
    void listMoreThanFiveHundredProjectsViaJsonApi() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/project")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("data.id", hasItems(seededProjectIds()));
    }

    @Test
    void listMoreThanFiveHundredProjectsViaProjectsPageGraphQl() {
        String query = "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "project { edges { node { id name description } } } } } } }";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", not(hasKey("errors")))
                .body("data.organization.edges[0].node.project.edges.node.id", hasItems(seededProjectIds()));
    }

    @Test
    void listMoreThanFiveHundredProjectsViaGraphQlAsProjectAccessOnlyCaller() {
        String query = "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "project { edges { node { id name description } } } } } } }";
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        long start = System.nanoTime();
        long statements;
        long projectAccessFetches = 0;
        long elapsedMillis;
        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT(PROJECT_ONLY_TEAM))
                    .contentType("application/json")
                    .body(Map.of("query", query))
                    .when()
                    .post("/graphql/api/v1")
                    .then()
                    .assertThat()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.OK.value())
                    .body("$", not(hasKey("errors")))
                    .body("data.organization.edges[0].node.project.edges.node.id", hasItems(seededProjectIds()));
        } finally {
            elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            statements = statistics.getPrepareStatementCount();
            System.out.printf("PROJECT_ACCESS_ONLY_METRICS projects=%d statements=%d elapsedMs=%d%n",
                    SEEDED_PROJECTS, statements, elapsedMillis);
            for (String role : statistics.getCollectionRoleNames()) {
                var collectionStatistics = statistics.getCollectionStatistics(role);
                if (collectionStatistics.getFetchCount() > 0) {
                    System.out.printf("COLLECTION_FETCH role=%s fetches=%d loads=%d%n",
                            role, collectionStatistics.getFetchCount(), collectionStatistics.getLoadCount());
                    if (role.equals(Project.class.getName() + ".projectAccess")) {
                        projectAccessFetches = collectionStatistics.getFetchCount();
                    }
                }
            }
            statistics.setStatisticsEnabled(false);
        }
        org.junit.jupiter.api.Assertions.assertTrue(statements < 150,
                "expected fewer than 150 total statements but ran " + statements + " in " + elapsedMillis + "ms");
        org.junit.jupiter.api.Assertions.assertTrue(projectAccessFetches <= 10,
                "expected batched projectAccess loading but fetched " + projectAccessFetches + " collections");
    }

    @Test
    void explicitPaginationReturnsAccurateTotalsAsOrganizationManager() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/project"
                        + "?filter[project]=name==pagination-3783*&sort=name&page[size]=50&page[number]=2&page[totals]=true")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("data.size()", org.hamcrest.Matchers.is(50))
                .body("data[0].attributes.name", org.hamcrest.Matchers.is("pagination-3783-0050"))
                .body("meta.page.totalRecords", org.hamcrest.Matchers.is(SEEDED_PROJECTS));
    }

    @Test
    void explicitPaginationReturnsAccurateTotalsAsProjectAccessOnlyCaller() {
        String query = "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "project(first: 25, after: \"25\", sort: \"-name\", filter: \"name=ini=*pagination-3783*\") { "
                + "edges { node { name } } pageInfo { totalRecords hasNextPage } } } } } }";

        given()
                .headers("Authorization", "Bearer " + generatePAT(PROJECT_ONLY_TEAM))
                .contentType("application/json")
                .body(Map.of("query", query))
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", not(hasKey("errors")))
                .body("data.organization.edges[0].node.project.edges.size()", org.hamcrest.Matchers.is(25))
                .body("data.organization.edges[0].node.project.edges[0].node.name",
                        org.hamcrest.Matchers.is("pagination-3783-0475"))
                .body("data.organization.edges[0].node.project.pageInfo.totalRecords",
                        org.hamcrest.Matchers.is(SEEDED_PROJECTS))
                .body("data.organization.edges[0].node.project.pageInfo.hasNextPage",
                        org.hamcrest.Matchers.is(true));
    }

    @Test
    void callerWithoutAccessSeesNoProjects() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("NOT_A_TEAM"))
                .when()
                .get("/api/v1/project?page[totals]=true&page[size]=10")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("data.size()", org.hamcrest.Matchers.is(0));
    }

    private String[] seededProjectIds() {
        return seeded.stream().map(project -> project.getId().toString()).toArray(String[]::new);
    }
}
