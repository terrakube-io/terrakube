package io.terrakube.api;

import io.restassured.config.DecoderConfig;
import io.restassured.config.RestAssuredConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

import static io.restassured.RestAssured.given;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.mockito.Mockito.when;

/**
 * A plan or apply's structured output context, or a raw step log, is served as one uncompressed
 * JSON or text response, confirmed live at 7.26 MB for a job with 12,014 resources and no
 * Content-Encoding header even with Accept-Encoding: gzip sent. See docs/ops/api-response-compression.md.
 */
class ResponseCompressionTests extends ServerApplicationTests {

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
    void compressesALargeJsonResponseWhenTheClientAcceptsGzip() {
        given()
                .config(RestAssuredConfig.config().decoderConfig(DecoderConfig.decoderConfig().noContentDecoders()))
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Origin", uiUrl)
                .header("Accept-Encoding", "gzip")
                .queryParam("include", "job,variable,history,schedule,vcs,agent,organization,webhook,reference,project")
                .when()
                .get(WORKSPACE_PATH)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .header("Content-Encoding", equalTo("gzip"));
    }
}
