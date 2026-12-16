package io.terrakube.api;

import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * On Postgres the insert of a duplicate workspace variable only fails when the transaction commits, outside Elide's
 * flush, so it reaches the client as a Spring DuplicateKeyException instead of an Elide TransactionException.
 */
class VariableDuplicateKeyPostgresTests extends PostgresServerApplicationTests {

    private ValidatableResponse post(String path, String body) {
        return given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body(body)
                .when()
                .post(path)
                .then()
                .log()
                .ifValidationFails();
    }

    private static String variable(String key) {
        return "{\"data\":{\"type\":\"variable\",\"attributes\":{\"key\":\"" + key + "\",\"value\":\"v\","
                + "\"sensitive\":false,\"hcl\":false,\"category\":\"TERRAFORM\"}}}";
    }

    @Test
    void creatingAVariableWithAnExistingKeyIsAConflictNotAServerError() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String organizationId = post("/api/v1/organization",
                "{\"data\":{\"type\":\"organization\",\"attributes\":{\"name\":\"dup-var-" + suffix + "\","
                        + "\"description\":\"duplicate variable\",\"executionMode\":\"remote\"}}}")
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");
        post("/api/v1/organization/" + organizationId + "/team",
                "{\"data\":{\"type\":\"team\",\"attributes\":{\"name\":\"TERRAKUBE_ADMIN\",\"role\":\"custom\","
                        + "\"manageState\":true,\"manageCollection\":true,\"manageJob\":true,\"manageWorkspace\":true,"
                        + "\"manageModule\":true,\"manageProvider\":true,\"manageVcs\":true,\"manageTemplate\":true,"
                        + "\"managePolicies\":true,\"planJob\":true,\"approveJob\":true,\"destroyJob\":true}}}")
                .statusCode(HttpStatus.CREATED.value());
        String workspaceId = post("/api/v1/organization/" + organizationId + "/workspace",
                "{\"data\":{\"type\":\"workspace\",\"attributes\":{\"name\":\"networking\",\"source\":\"empty\","
                        + "\"branch\":\"remote-content\",\"iacType\":\"terraform\",\"terraformVersion\":\"1.9.8\","
                        + "\"executionMode\":\"remote\"}}}")
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");
        String variables = "/api/v1/organization/" + organizationId + "/workspace/" + workspaceId + "/variable";

        post(variables, variable("region")).statusCode(HttpStatus.CREATED.value());

        post(variables, variable("region"))
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].detail", equalTo("This operation conflicts with data that already exists."));
    }
}
