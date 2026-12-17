package io.terrakube.api;

import io.restassured.response.Response;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// A field with its own read permission (a sensitive variable value, a VCS token, an SSH key) cannot be used in a
// filter or a sort. The API refuses such requests before any query runs, for JSON:API and GraphQL alike.
class ProtectedFieldQueryGuardTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String SENSITIVE_VALUE = "qz7" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

    private static final String PROTECTED_MESSAGE = "cannot filter or sort on a protected field";

    private Team team;
    private Workspace workspace;
    private Variable secretVariable;
    private Variable plainVariable;
    private String viewerToken;

    @BeforeEach
    void seed() {
        valueOperations = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();

        String group = "protected-field-viewers-" + UUID.randomUUID();
        team = new Team();
        team.setName(group);
        team.setRole("read");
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
        team.setOrganization(organization);
        team = teamRepository.saveAndFlush(team);
        viewerToken = generatePAT(group);

        workspace = new Workspace();
        workspace.setName("protected-field-" + UUID.randomUUID());
        workspace.setSource("https://github.com/terrakube-io/terrakube.git");
        workspace.setBranch("main");
        workspace.setIacType("terraform");
        workspace.setTerraformVersion("1.13.1");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.saveAndFlush(workspace);

        secretVariable = variable("guarded_value", SENSITIVE_VALUE, true);
        plainVariable = variable("plain_value", "plain", false);
    }

    @AfterEach
    void cleanUp() {
        variableRepository.deleteAll(java.util.List.of(secretVariable, plainVariable));
        workspaceRepository.delete(workspace);
        teamRepository.delete(team);
    }

    @Test
    void viewerReadsNoSensitiveValue() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get(variablePath() + "/" + secretVariable.getId())
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.value", nullValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"qz7*", "zz9x*"})
    void graphQlWorkspaceListRefusesFilterOnVariableValue(String pattern) {
        Response response = graphQl(viewerToken, "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "workspace(first: \"1\", after: \"0\", filter: \"id=='" + workspace.getId() + "';variable.value=='"
                + pattern + "'\") { edges { node { id } } pageInfo { totalRecords } } } } } }");

        response.then()
                .log().ifValidationFails()
                .body("errors[0].message", containsString(PROTECTED_MESSAGE))
                .body(not(containsString("totalRecords")));
    }

    @Test
    void graphQlRefusesVariableValueFilterNextToAComputedAttribute() {
        // An OR with a computed attribute is filtered in memory, out of the data store's sight.
        Response response = graphQl(viewerToken, "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "workspace(filter: \"id=='" + workspace.getId() + "';(variable.value=='qz7*',effectiveAgentId=='none')\")"
                + " { edges { node { id } } pageInfo { totalRecords } } } } } }");

        response.then()
                .log().ifValidationFails()
                .body("errors[0].message", containsString(PROTECTED_MESSAGE))
                .body(not(containsString("totalRecords")));
    }

    @Test
    void graphQlNestedVariableListRefusesFilterOnValue() {
        Response response = graphQl(viewerToken, "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "workspace(ids: [\"" + workspace.getId() + "\"]) { edges { node { "
                + "variable(filter: \"value=='qz7*'\") { edges { node { id key } } } } } } } } } }");

        response.then()
                .log().ifValidationFails()
                .body("errors[0].message", containsString(PROTECTED_MESSAGE))
                .body(not(containsString("guarded_value")));
    }

    @Test
    void graphQlNestedVariableListRefusesSortOnValue() {
        Response response = graphQl(viewerToken, "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "workspace(ids: [\"" + workspace.getId() + "\"]) { edges { node { "
                + "variable(sort: \"value\") { edges { node { id key } } } } } } } } } }");

        response.then()
                .log().ifValidationFails()
                .body("errors[0].message", containsString(PROTECTED_MESSAGE))
                .body(not(containsString("guarded_value")));
    }

    @Test
    void jsonApiRefusesFilterOnVariableValue() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get(variablePath() + "?filter[variable]=value=='qz7*'")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString(PROTECTED_MESSAGE));
    }

    @Test
    void jsonApiRefusesSortOnVariableValue() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get(variablePath() + "?sort=value")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString(PROTECTED_MESSAGE));
    }

    @Test
    void jsonApiRefusesWorkspaceFilterAcrossVariableValue() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/workspace?filter[workspace]=id=='"
                        + workspace.getId() + "';variable.value=='qz7*'&page[totals]")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString(PROTECTED_MESSAGE));
    }

    @Test
    void jsonApiRefusesSortAcrossToOneRelationIntoVcsToken() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/workspace?sort=vcs.accessToken")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString(PROTECTED_MESSAGE));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "vcs?filter[vcs]=accessToken=='a*'",
            "vcs?filter[vcs]=clientSecret=='a*'",
            "vcs?filter[vcs]=privateKey=='a*'",
            "vcs?sort=accessToken",
            "ssh?filter[ssh]=privateKey=='a*'",
            "globalvar?filter[globalvar]=value=='a*'"
    })
    void jsonApiRefusesOtherProtectedFields(String query) {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/" + query)
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString(PROTECTED_MESSAGE));
    }

    @Test
    void filtersAndSortsOnOrdinaryFieldsStillWork() {
        given()
                .headers("Authorization", "Bearer " + viewerToken)
                .when()
                .get(variablePath() + "?filter[variable]=key=='guarded_value';sensitive==true&sort=key")
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .body("data.size()", equalTo(1))
                .body("data[0].id", equalTo(secretVariable.getId().toString()));

        Response response = graphQl(viewerToken, "{ organization(ids: [\"" + ORGANIZATION_ID + "\"]) { edges { node { "
                + "workspace(first: \"1\", after: \"0\", filter: \"id=='" + workspace.getId()
                + "';name=='" + workspace.getName() + "'\") { edges { node { id } } pageInfo { totalRecords } } } } } }");
        response.then()
                .log().ifValidationFails()
                .body("errors", nullValue())
                .body("data.organization.edges[0].node.workspace.pageInfo.totalRecords", equalTo(1));
    }

    private Response graphQl(String token, String query) {
        return given()
                .headers("Authorization", "Bearer " + token)
                .contentType("application/json")
                .body(Map.of("query", query))
                .when()
                .post("/graphql/api/v1");
    }

    private String variablePath() {
        return "/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspace.getId() + "/variable";
    }

    private Variable variable(String key, String value, boolean sensitive) {
        Variable variable = new Variable();
        variable.setKey(key);
        variable.setValue(value);
        variable.setSensitive(sensitive);
        variable.setHcl(false);
        variable.setCategory(Category.ENV);
        variable.setWorkspace(workspace);
        return variableRepository.saveAndFlush(variable);
    }
}
