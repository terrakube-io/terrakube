package io.terrakube.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.mockito.Mockito.when;

/**
 * A user signed in through Dex with Microsoft Entra ID carries one group claim per group membership,
 * so the bearer token can be far larger than Tomcat's 8 KB default request header limit. Tomcat then
 * answers 400 before Spring runs, without CORS headers, and the UI shows "Network Error" (#4031).
 */
class LargeRequestHeaderTests extends ServerApplicationTests {

    private static final String WORKSPACE_PATH =
            "/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc";

    @Value("${io.terrakube.ui.url}")
    private String uiUrl;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void workspaceLoadsForUserWithManyGroupClaims() {
        String authorization = "Bearer " + generatePAT(groupsWithExtraMemberships(300));
        assertThat(authorization.length()).isBetween(12 * 1024, 20 * 1024);

        given()
                .headers("Authorization", authorization, "Origin", uiUrl)
                .queryParam("include", "job,variable,history,schedule,vcs,agent,organization,webhook,reference,project")
                .when()
                .get(WORKSPACE_PATH)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .header("Access-Control-Allow-Origin", uiUrl)
                .body("data.attributes.name", equalTo("sample_simple"));
    }

    @Test
    void requestHeaderAboveTheLimitIsStillRejected() {
        String authorization = "Bearer " + generatePAT(groupsWithExtraMemberships(1000));
        assertThat(authorization.length()).isGreaterThan(32 * 1024);

        given()
                .headers("Authorization", authorization)
                .when()
                .get(WORKSPACE_PATH)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    private static String[] groupsWithExtraMemberships(int extraGroups) {
        List<String> groups = new ArrayList<>();
        groups.add("TERRAKUBE_DEVELOPERS");
        for (int i = 0; i < extraGroups; i++) {
            // Entra ID group object IDs are GUIDs.
            groups.add(UUID.randomUUID().toString());
        }
        return groups.toArray(String[]::new);
    }
}
