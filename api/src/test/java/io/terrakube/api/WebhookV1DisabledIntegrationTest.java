package io.terrakube.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static io.restassured.RestAssured.given;

@TestPropertySource(properties = "io.terrakube.webhook.v1.disabled=true")
class WebhookV1DisabledIntegrationTest extends ServerApplicationTests {

    @Test
    void webhookV1Returns404WhenDisabledForValidUuid() {
        given()
                .contentType("application/json")
                .body("{}")
                .when()
                .post("/webhook/v1/" + UUID.randomUUID())
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void webhookV1Returns404WhenDisabledForInvalidUuid() {
        given()
                .contentType("application/json")
                .body("{}")
                .when()
                .post("/webhook/v1/not-a-uuid")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());
    }
}
