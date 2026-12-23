package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import io.terrakube.api.repository.CollectionRepository;
import io.terrakube.api.repository.ItemRepository;
import io.terrakube.api.repository.ReferenceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.collection.Collection;
import io.terrakube.api.rs.collection.Reference;
import io.terrakube.api.rs.collection.ReferenceScope;
import io.terrakube.api.rs.collection.item.Item;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.parameters.Category;

// Collections attached to a project or to the whole organization, through the same endpoint workspaces use.
class ReferenceScopeTests extends ServerApplicationTests {

    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";

    @Autowired
    private CollectionRepository collectionRepository;
    @Autowired
    private ItemRepository itemRepository;
    @Autowired
    private ReferenceRepository referenceRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Organization organization;
    private Project project;
    private Collection collection;

    @BeforeEach
    void seed() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        organization = organizationRepository.findById(UUID.fromString(ORG)).orElseThrow();
        // TERRAKUBE_DEVELOPERS creates the references; grant what that needs instead of relying on
        // another test class having done it earlier in the same JVM.
        Team developers = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7")).orElseThrow();
        developers.setManageCollection(true);
        teamRepository.save(developers);

        project = new Project();
        project.setName("scope-" + UUID.randomUUID());
        project.setOrganization(organization);
        project = projectRepository.save(project);

        collection = new Collection();
        collection.setName("scope-" + UUID.randomUUID());
        collection.setPriority(1);
        collection.setOrganization(organization);
        collection = collectionRepository.saveAndFlush(collection);
        Item item = new Item();
        item.setKey("SCOPED_KEY");
        item.setValue("v");
        item.setCategory(Category.ENV);
        item.setCollection(collection);
        itemRepository.saveAndFlush(item);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("delete from reference where collection_id = ?", collection.getId().toString());
        jdbcTemplate.update("delete from item where collection_id = ?", collection.getId().toString());
        jdbcTemplate.update("delete from collection where id = ?", collection.getId().toString());
        jdbcTemplate.update("delete from project where id = ?", project.getId().toString());
    }

    @Test
    void aProjectScopedReferenceCanBeCreatedAndIsFoundForTheProject() {
        createReference("PROJECT", project.getId().toString(), HttpStatus.CREATED.value());

        List<Reference> found = referenceRepository.findByProjectWithCollectionItems(project, ReferenceScope.PROJECT);

        assertThat(found).hasSize(1);
        assertThat(found.get(0).getCollection().getItem()).extracting(Item::getKey).containsExactly("SCOPED_KEY");
    }

    @Test
    void anOrganizationScopedReferenceNeedsNoTarget() {
        createReference("ORGANIZATION", null, HttpStatus.CREATED.value());

        assertThat(referenceRepository.findByOrganizationWithCollectionItems(organization, ReferenceScope.ORGANIZATION))
                .extracting(r -> r.getCollection().getId()).contains(collection.getId());
    }

    @Test
    void attachingTheSameCollectionToTheSameProjectTwiceIsAConflict() {
        createReference("PROJECT", project.getId().toString(), HttpStatus.CREATED.value());

        createReference("PROJECT", project.getId().toString(), HttpStatus.CONFLICT.value());

        assertThat(referenceRepository.findByProjectWithCollectionItems(project, ReferenceScope.PROJECT)).hasSize(1);
    }

    @Test
    void attachingTheSameCollectionToTheOrganizationTwiceIsAConflict() {
        createReference("ORGANIZATION", null, HttpStatus.CREATED.value());

        createReference("ORGANIZATION", null, HttpStatus.CONFLICT.value());
    }

    @Test
    void aProjectScopedReferenceWithoutAProjectIsRejected() {
        createReference("PROJECT", null, HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void anOrganizationScopedReferenceWithAProjectIsRejected() {
        createReference("ORGANIZATION", project.getId().toString(), HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void aWorkspaceReferenceWithoutAWorkspaceIsRejected() {
        createReference("WORKSPACE", null, HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void aProjectOfAnotherOrganizationCannotBeAttached() {
        Organization other = organizationRepository.findById(UUID.fromString("3a130a1c-d96f-4f99-83b8-58d472567e3a")).orElseThrow();
        Project foreign = new Project();
        foreign.setName("foreign-" + UUID.randomUUID());
        foreign.setOrganization(other);
        foreign = projectRepository.save(foreign);
        try {
            createReference("PROJECT", foreign.getId().toString(), "TERRAKUBE_DEVELOPERS", HttpStatus.FORBIDDEN.value());
            assertThat(referenceRepository.findByProjectWithCollectionItems(foreign, ReferenceScope.PROJECT)).isEmpty();
        } finally {
            jdbcTemplate.update("delete from reference where project_id = ?", foreign.getId().toString());
            jdbcTemplate.update("delete from project where id = ?", foreign.getId().toString());
        }
    }

    @Test
    void aCallerWithoutAnOrganizationTeamCannotAttachACollection() {
        createReference("PROJECT", project.getId().toString(), "SCOPE_NOT_A_MEMBER", HttpStatus.FORBIDDEN.value());

        assertThat(referenceRepository.findByProjectWithCollectionItems(project, ReferenceScope.PROJECT)).isEmpty();
    }

    // Only a superuser may change the scope, and even then the target the scope needs must be there.
    @Test
    void anExistingReferenceCannotBeChangedIntoAScopeItDoesNotFit() {
        createReference("ORGANIZATION", null, HttpStatus.CREATED.value());
        Reference created = referenceRepository.findByOrganizationWithCollectionItems(organization, ReferenceScope.ORGANIZATION)
                .stream().filter(r -> r.getCollection().getId().equals(collection.getId())).findFirst().orElseThrow();

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"reference\",\"id\":\"" + created.getId()
                        + "\",\"attributes\":{\"scope\":\"PROJECT\"}}}")
                .when()
                .patch("/api/v1/organization/" + ORG + "/collection/" + collection.getId() + "/reference/" + created.getId())
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void theProjectVariablesTabQueryFindsTheReferenceThatAttachesACollectionToTheProject() {
        createReference("PROJECT", project.getId().toString(), HttpStatus.CREATED.value());
        String filter = "scope=='PROJECT';project.id=='" + project.getId() + "'";
        String query = "{ organization(ids: [\"" + ORG + "\"]) { edges { node { collection(filter: \"id==" + collection.getId()
                + "\") { edges { node { id item { edges { node { id } } } reference(filter: \"" + filter.replace("\"", "\\\"")
                + "\") { edges { node { id } } } } } } } } } }";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query))
                .when().post("/graphql/api/v1")
                .then().log().ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                .body("data.organization.edges[0].node.collection.edges[0].node.reference.edges.size()", org.hamcrest.Matchers.is(1))
                .body("data.organization.edges[0].node.collection.edges[0].node.item.edges.size()", org.hamcrest.Matchers.is(1));
    }

    @Test
    void effectiveVariableQueryKeepsOverlappingScopesAndHidesSensitiveValues() {
        var workspace = workspaceRepository.findAllByOrganization(organization).getFirst();
        createReference("PROJECT", project.getId().toString(), 201);
        createReference("ORGANIZATION", null, 201);
        Item secret = new Item();
        secret.setKey("SECRET");
        secret.setValue("hidden-test-value");
        secret.setSensitive(true);
        secret.setCategory(Category.ENV);
        secret.setCollection(collection);
        itemRepository.saveAndFlush(secret);
        String query = """
                query ($org: String!, $project: String!, $ws: String!, $parent: String, $child: String) {
                  organization(ids: [$org]) { edges { node {
                    project(ids: [$project]) { edges { node { projectTag(sort: "id") { edges { node { id } } } } } }
                    plain: globalvar(filter: "sensitive==false", sort: "id") { edges { node { id key value } } }
                    hidden: globalvar(filter: "sensitive==true", sort: "id") { edges { node { id key } } }
                    workspace(ids: [$ws]) { edges { node {
                      project { edges { node { id } } }
                      plain: variable(filter: "sensitive==false", sort: "id") { edges { node { id key value } } }
                      hidden: variable(filter: "sensitive==true", sort: "id") { edges { node { id key } } }
                    } } }
                    collection(filter: $parent, sort: "id") { edges { node {
                      id name priority
                      plain: item(filter: "sensitive==false", sort: "id") { edges { node { id key value } } }
                      hidden: item(filter: "sensitive==true", sort: "id") { edges { node { id key } } }
                      reference(filter: $child, sort: "id") { edges { node { id scope } } }
                    } } }
                  } } }
                }
                """;
        String ws = "workspace.id==\"" + workspace.getId() + "\"";
        String orgScope = "scope=='ORGANIZATION'";
        String proj = "project.id==\"" + project.getId() + "\"";
        var body = Map.of("query", query, "variables", Map.of(
                "org", ORG, "project", project.getId().toString(), "ws", workspace.getId().toString(),
                "parent", "reference." + ws + ",reference." + orgScope + ",reference." + proj,
                "child", ws + "," + orgScope + "," + proj));
        String path = "data.organization.edges[0].node.collection.edges.find { it.node.id == '"
                + collection.getId() + "' }.node.";
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json").body(body).post("/graphql/api/v1").then().statusCode(200)
                .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                .body(path + "plain.edges.node.key", org.hamcrest.Matchers.contains("SCOPED_KEY"))
                .body(path + "hidden.edges.node.key", org.hamcrest.Matchers.contains("SECRET"))
                .body(path + "reference.edges.node.scope", org.hamcrest.Matchers.containsInAnyOrder("PROJECT", "ORGANIZATION"))
                .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(secret.getValue())));
        given().headers("Authorization", "Bearer " + generatePAT("SCOPE_NOT_A_MEMBER"))
                .contentType("application/json").body(body).post("/graphql/api/v1").then()
                .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("SCOPED_KEY")))
                .body(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(secret.getId().toString())));
    }

    @Test
    void filteredCollectionIncludesOnlyTheMatchingReferencesAndPagesItems() {
        createReference("PROJECT", project.getId().toString(), 201);
        createReference("ORGANIZATION", null, 201);
        var items = IntStream.range(0, 500).mapToObj(i -> {
            Item item = new Item();
            item.setKey("KEY_" + i);
            item.setValue("v");
            item.setCategory(Category.ENV);
            item.setCollection(collection);
            return item;
        }).toList();
        itemRepository.saveAllAndFlush(items);
        String query = """
                query ($org: String!, $filter: String, $child: String, $items: String) {
                  organization(ids: [$org]) { edges { node {
                    collection(filter: $filter, sort: "id") {
                      edges { node {
                        id
                        reference(filter: $child, sort: "id") {
                          edges { node { id scope } }
                        }
                        item(filter: $items, sort: "id") {
                          edges { node { id key } }
                        }
                      } }
                    }
                  } } }
                }
                """;
        var ids = jdbcTemplate.queryForList("select id from item where collection_id = ? order by id",
                String.class, collection.getId().toString());
        String target = "project.id=='" + project.getId() + "'";
        String path = "data.organization.edges[0].node.collection.edges[0].node.";
        String scope = "scope=='ORGANIZATION'";
        String workspace = "workspace.id=='" + UUID.randomUUID() + "'";
        String parents = "reference." + target + ",reference." + scope + ",reference." + workspace;
        var first = given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of(
                        "org", ORG, "filter", parents, "child", target, "items", "sensitive==false")))
                .post("/graphql/api/v1").then().statusCode(200)
                .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                .extract().jsonPath().getList(path + "item.edges.node.id", String.class);
        assertThat(first).containsExactlyElementsOf(ids.subList(0, 500));
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of(
                        "org", ORG, "filter", parents, "child", target,
                        "items", "(sensitive==false);id=gt=" + first.getLast())))
                .post("/graphql/api/v1").then().log().ifValidationFails().statusCode(200)
                .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                .body(path + "id", org.hamcrest.Matchers.is(collection.getId().toString()))
                .body(path + "reference.edges.size()", org.hamcrest.Matchers.is(1))
                .body(path + "reference.edges[0].node.scope", org.hamcrest.Matchers.is("PROJECT"))
                .body(path + "item.edges[0].node.id", org.hamcrest.Matchers.is(ids.get(500)))
                .body(path + "item.edges.size()", org.hamcrest.Matchers.is(1));
    }

    @Test
    void projectCollectionsPagePastFiveHundredMatchesAndExcludeUnrelatedRows() {
        String prefix = "paging-" + UUID.randomUUID();
        String target = project.getId().toString();
        var ids = IntStream.range(0, 1002).mapToObj(i -> UUID.randomUUID().toString()).sorted().toList();
        var matching = ids.subList(501, 1002);
        try {
            jdbcTemplate.batchUpdate("insert into collection (id, name, priority, organization_id) values (?, ?, 1, ?)",
                    ids.stream().map(id -> new Object[]{id, prefix + id, ORG}).toList());
            jdbcTemplate.batchUpdate("insert into reference (id, collection_id, scope, project_id) values (?, ?, 'PROJECT', ?)",
                    matching.stream().map(id -> new Object[]{UUID.randomUUID().toString(), id, target}).toList());
            // A second matching reference must not use up a slot on the first page.
            jdbcTemplate.update("insert into reference (id, collection_id, scope) values (?, ?, 'ORGANIZATION')",
                    UUID.randomUUID().toString(), matching.getFirst());
            String filter = "reference.project.id=='" + target + "',reference.scope=='ORGANIZATION'";
            var first = collectionIds(filter);
            assertThat(first).containsExactlyElementsOf(matching.subList(0, 500));
            assertThat(collectionIds("(" + filter + ");id=gt=\"" + first.getLast() + "\"")).containsExactly(matching.getLast());
        } finally {
            jdbcTemplate.update("delete from reference where collection_id = ?", matching.getFirst());
            jdbcTemplate.update("delete from reference where project_id = ?", target);
            jdbcTemplate.update("delete from collection where name like ?", prefix + "%");
        }
    }

    private List<String> collectionIds(String filter) {
        String query = """
                query ($org: String!, $filter: String) {
                  organization(ids: [$org]) { edges { node {
                    collection(filter: $filter, sort: "id") { edges { node { id } } }
                  } } }
                }
                """;
        return given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of("org", ORG, "filter", filter)))
                .post("/graphql/api/v1").then().statusCode(200)
                .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                .extract().jsonPath().getList("data.organization.edges[0].node.collection.edges.node.id", String.class);
    }

    @Test
    void projectPreflightIncludesBothAttachmentOnlyAndExemptionOnlySets() {
        String attached = UUID.randomUUID().toString();
        String exempt = UUID.randomUUID().toString();
        String target = project.getId().toString();
        try {
            for (String id : List.of(attached, exempt)) {
                jdbcTemplate.update("insert into policy_set (id, name, organization_id, enforcement_level, global) "
                        + "values (?, ?, ?, 'HARD_MANDATORY', false)", id, id, ORG);
            }
            jdbcTemplate.update("insert into policy_attachment (id, policy_set_id, project_id) values (?, ?, ?)",
                    UUID.randomUUID().toString(), attached, target);
            jdbcTemplate.update("insert into policy_exemption (id, policy_set_id, project_id, organization_id, "
                    + "rule_id, ticket_reference, justification) values (?, ?, ?, ?, 'rule', 'ticket', 'test')",
                    UUID.randomUUID().toString(), exempt, target, ORG);
            String query = """
                    query ($org: String!, $filter: String, $child: String) {
                      organization(ids: [$org]) { edges { node {
                        policySet(filter: $filter, sort: "id") {
                          edges { node {
                            id
                            attachments(filter: $child, sort: "id") {
                              edges { node { id } }
                            }
                            exemptions(filter: $child, sort: "id") {
                              edges { node { id } }
                            }
                          } }
                        }
                      } } }
                    }
                    """;
            String child = "project.id=='" + target + "'";
            String path = "data.organization.edges[0].node.policySet.";
            given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"))
                    .contentType("application/json")
                    .body(Map.of("query", query, "variables", Map.of(
                            "org", ORG, "filter", "attachments." + child + ",exemptions." + child, "child", child)))
                    .post("/graphql/api/v1").then().log().ifValidationFails().statusCode(200)
                    .body("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("errors")))
                    .body(path + "edges.size()", org.hamcrest.Matchers.is(2))
                    .body(path + "edges.node.id", org.hamcrest.Matchers.containsInAnyOrder(attached, exempt));
        } finally {
            jdbcTemplate.update("delete from policy_attachment where policy_set_id = ?", attached);
            jdbcTemplate.update("delete from policy_exemption where policy_set_id = ?", exempt);
            jdbcTemplate.update("delete from policy_set where id in (?, ?)", attached, exempt);
        }
    }

    private void createReference(String scope, String projectId, int expectedStatus) {
        createReference(scope, projectId, "TERRAKUBE_DEVELOPERS", expectedStatus);
    }

    private void createReference(String scope, String projectId, String team, int expectedStatus) {
        String relationships = projectId == null ? ""
                : ",\"project\":{\"data\":{\"type\":\"project\",\"id\":\"" + projectId + "\"}}";
        given()
                .headers("Authorization", "Bearer " + generatePAT(team),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"reference\",\"attributes\":{\"description\":\"scope test\",\"scope\":\"" + scope
                        + "\"},\"relationships\":{\"collection\":{\"data\":{\"type\":\"collection\",\"id\":\""
                        + collection.getId() + "\"}}" + relationships + "}}}")
                .when()
                .post("/api/v1/organization/" + ORG + "/collection/" + collection.getId() + "/reference")
                .then()
                .log().ifValidationFails()
                .statusCode(expectedStatus);
    }
}
