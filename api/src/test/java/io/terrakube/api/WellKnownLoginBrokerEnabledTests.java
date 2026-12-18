package io.terrakube.api;

import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.contains;

class WellKnownLoginBrokerEnabledTests extends LoginBrokerEnabledTestBase {

    @Test
    void brokerEnabled_pointsAtTerrakube() {
        given().when().get("/.well-known/terraform.json")
            .then().statusCode(200)
            .body("'login.v1'.client", equalTo("terraform-cli"))
            .body("'login.v1'.authz", equalTo("http://127.0.0.1:18080/oauth/authorize"))
            .body("'login.v1'.token", equalTo("http://127.0.0.1:18080/oauth/token"))
            .body("'login.v1'.grant_types", hasItem("authz_code"))
            .body("'login.v1'.ports", contains(10000, 10010));
    }
}
