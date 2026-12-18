package io.terrakube.api;

import io.restassured.response.Response;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;
import net.minidev.json.JSONArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * Starring a workspace. PROJECT_TEAM_MEMBER is a team of the demo organization without manage_workspace, so its
 * members see the workspaces that are in no project.
 */
class WorkspaceFavoriteTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String ALICE = "alice-favorites@terrakube.io";
    private static final String BOB = "bob-favorites@terrakube.io";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Workspace workspace;
    private String aliceToken;
    private String bobToken;

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        workspace = new Workspace();
        workspace.setName("favorite-" + UUID.randomUUID());
        workspace.setSource("https://github.com/terrakube-io/terrakube.git");
        workspace.setBranch("main");
        workspace.setIacType("terraform");
        workspace.setTerraformVersion("1.13.1");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.saveAndFlush(workspace);
        aliceToken = token(ALICE, "PROJECT_TEAM_MEMBER");
        bobToken = token(BOB, "PROJECT_TEAM_MEMBER");
    }

    @AfterEach
    void cleanUp() {
        if (workspaceRepository.existsById(workspace.getId())) {
            workspaceRepository.delete(workspace);
        }
    }

    @Test
    void aUserStarsAWorkspaceAndSeesOnlyTheirOwnStars() {
        // The owner is the caller, whatever the request says.
        star(aliceToken, BOB)
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .body("data.attributes.userId", equalTo(ALICE));
        star(bobToken, null)
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .body("data.attributes.userId", equalTo(BOB));

        listStars(aliceToken).then()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.userId", contains(ALICE));
        listStars(bobToken).then()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.userId", contains(BOB));
        // Not even a superuser reads someone else's stars.
        listStars(generatePAT("TERRAKUBE_ADMIN")).then()
                .statusCode(HttpStatus.OK.value())
                .body("data", empty());
    }

    @Test
    void starringTwiceIsAConflict() {
        star(aliceToken, null).then().statusCode(HttpStatus.CREATED.value());
        star(aliceToken, null).then().statusCode(HttpStatus.CONFLICT.value());
        assertEquals(1, favoriteRows());
    }

    @Test
    void onlyTheOwnerDeletesAStar() {
        String bobStar = star(bobToken, null).then()
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");

        given()
                .headers("Authorization", "Bearer " + aliceToken)
                .when()
                .delete(favoritePath() + "/" + bobStar)
                .then()
                .statusCode(anyOf(equalTo(HttpStatus.FORBIDDEN.value()), equalTo(HttpStatus.NOT_FOUND.value())));
        assertEquals(1, favoriteRows());

        given()
                .headers("Authorization", "Bearer " + bobToken)
                .when()
                .delete(favoritePath() + "/" + bobStar)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
        assertEquals(0, favoriteRows());
    }

    @Test
    void aUserWhoCannotSeeTheWorkspaceCannotStarIt() {
        star(token("carol-favorites@terrakube.io", "NOT_A_TEAM_OF_THIS_ORGANIZATION"), null)
                .then()
                .statusCode(anyOf(equalTo(HttpStatus.FORBIDDEN.value()), equalTo(HttpStatus.NOT_FOUND.value())));
        assertEquals(0, favoriteRows());
    }

    @Test
    void theWorkspaceListFiltersOnTheCallersStars() {
        star(aliceToken, null).then().statusCode(HttpStatus.CREATED.value());
        star(bobToken, null).then().statusCode(HttpStatus.CREATED.value());

        String query = "query ($orgId: String!, $filter: String) { organization(ids: [$orgId]) { edges { node { "
                + "workspace(filter: $filter) { edges { node { id favorite { edges { node { userId } } } } } } } } } }";
        Response response = given()
                .headers("Authorization", "Bearer " + aliceToken)
                .contentType("application/json")
                .body(Map.of("query", query, "variables", Map.of("orgId", ORGANIZATION_ID,
                        "filter", "favorite.userId=='" + ALICE + "'")))
                .when()
                .post("/graphql/api/v1");
        response.then().statusCode(HttpStatus.OK.value());

        List<Map<String, Object>> nodes = response.jsonPath().getList("data.organization.edges[0].node.workspace.edges.node");
        assertEquals(List.of(workspace.getId().toString()), nodes.stream().map(node -> node.get("id")).toList());
        assertEquals(List.of(ALICE), response.jsonPath().getList(
                "data.organization.edges[0].node.workspace.edges[0].node.favorite.edges.node.userId"));
    }

    @Test
    void starsGoWithTheirWorkspace() {
        star(aliceToken, null).then().statusCode(HttpStatus.CREATED.value());
        assertEquals(1, favoriteRows());

        workspaceRepository.delete(workspace);
        assertEquals(0, favoriteRows());
    }

    private Response star(String token, String userId) {
        // Without a userId, the body the UI sends.
        String attributes = userId == null ? "" : ",\"attributes\":{\"userId\":\"" + userId + "\"}";
        return given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace_favorite\"" + attributes + "}}")
                .when()
                .post(favoritePath());
    }

    private Response listStars(String token) {
        return given()
                .headers("Authorization", "Bearer " + token)
                .when()
                .get(favoritePath());
    }

    private String favoritePath() {
        return "/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId() + "/favorite";
    }

    private int favoriteRows() {
        return jdbcTemplate.queryForObject("select count(*) from workspace_favorite where workspace_id = ?",
                Integer.class, workspace.getId().toString());
    }

    private String token(String email, String group) {
        JSONArray groups = new JSONArray();
        groups.appendElement(group);
        return patService.createToken(1, "Terrakube Test", "Terrakube Test", email, groups);
    }
}
