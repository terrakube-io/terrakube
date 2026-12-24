package io.terrakube.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.Mockito.when;

/**
 * A request that Spring MVC itself refuses keeps its 4xx status on every surface, whichever
 * {@code @RestControllerAdvice} answers it, instead of reaching a handler's catch-all.
 */
class SpringMvcErrorStatusIntegrationTest extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    private String bearer() {
        return "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS");
    }

    @Test
    void aControllerWithoutItsOwnHandlerAnswersAProblemDetail() {
        given()
                .headers("Authorization", bearer()).when()
                .put("/pat/v1")
                .then()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED.value())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                .body("status", equalTo(405));
    }

    @Test
    void anUnreadableBodyOnTheApiSurfaceIsABadRequest() {
        given()
                .headers("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON_VALUE)
                .body("not json").when()
                .post("/notification/v1/organization/" + ORGANIZATION_ID + "/configuration/test")
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    }

    @Test
    void aJobIdThatIsNotANumberOnTheContextSurfaceIsABadRequestAndNotARetry() {
        given()
                .headers("Authorization", bearer()).when()
                .get("/context/v1/abc")
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .header("Retry-After", (String) null);
    }

    @Test
    void aRefusedLogStreamAnswersWithTheStatusAndNoBody() {
        given()
                .headers("Authorization", bearer())
                .accept(MediaType.TEXT_EVENT_STREAM_VALUE).when()
                .get("/tfoutput/v1/organization/" + ORGANIZATION_ID + "/job/999999/step/00000000-0000-0000-0000-000000000000/stream")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value())
                .body(emptyString());
    }

    @Test
    void aWebhookBodyThatIsNotJsonIsABadRequestWithNoBody() {
        given()
                .contentType(MediaType.APPLICATION_JSON_VALUE)
                .body("not json").when()
                .post("/webhook/v2/00000000-0000-0000-0000-000000000000")
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body(emptyString());
    }
}
