package io.terrakube.registry;

import org.apache.http.HttpStatus;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;

/**
 * The UI and the Terraform CLI send the registry the same bearer token as the API. A token that lists
 * many groups is larger than Tomcat's 8 KB default request header limit, and Tomcat then answers 400
 * before Spring runs (#4031). The limit applies to every path, so the discovery document covers it.
 */
class LargeRequestHeaderTests extends OpenRegistryApplicationTests {

    private static final String DISCOVERY_PATH = "/.well-known/terraform.json";

    @Test
    void tokenWithManyGroupClaimsIsAccepted() {
        given()
                .headers("Authorization", bearerTokenOfSize(16 * 1024))
                .when()
                .get(DISCOVERY_PATH)
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.SC_OK);
    }

    @Test
    void requestHeaderAboveTheLimitIsStillRejected() {
        given()
                .headers("Authorization", bearerTokenOfSize(40 * 1024))
                .when()
                .get(DISCOVERY_PATH)
                .then()
                .log().ifValidationFails()
                .statusCode(HttpStatus.SC_BAD_REQUEST);
    }

    private static String bearerTokenOfSize(int length) {
        return "Bearer " + "x".repeat(length);
    }
}
