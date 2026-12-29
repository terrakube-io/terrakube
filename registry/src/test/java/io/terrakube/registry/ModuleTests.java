package io.terrakube.registry;

import org.apache.http.HttpStatus;
import io.terrakube.registry.service.module.ModuleService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static io.restassured.RestAssured.when;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ModuleTests extends OpenRegistryApplicationTests{
    private static final String GRAPHQL_ENDPOINT="/graphql/api/v1";
    private static final String ORGANIZATION_SEARCH_BODY="{\n" +
            "    \"data\": {\n" +
            "        \"organization\": {\n" +
            "            \"edges\": [\n" +
            "                {\n" +
            "                    \"node\": {\n" +
            "                        \"id\": \"d9b58bd3-f3fc-4056-a026-1163297e80a8\",\n" +
            "                        \"name\": \"aws\"\n" +
            "                    }\n" +
            "                }\n" +
            "            ]\n" +
            "        }\n" +
            "    }\n" +
            "}";
    private static final String MODULE_SEARCH_BODY="{\n" +
            "    \"data\": {\n" +
            "        \"organization\": {\n" +
            "            \"edges\": [\n" +
            "                {\n" +
            "                    \"node\": {\n" +
            "                        \"id\": \"3a130a1c-d96f-4f99-83b8-58d472567e3a\",\n" +
            "                        \"name\": \"aws\",\n" +
            "                        \"module\": {\n" +
            "                            \"edges\": [\n" +
            "                                {\n" +
            "                                    \"node\": {\n" +
            "                                        \"id\": \"25778e8a-6989-4792-9f38-17bb3f09543b\",\n" +
            "                                        \"name\": \"vpc\",\n" +
            "                                        \"provider\": \"aws\",\n" +
            "                                        \"version\": {\n" +
            "                                            \"edges\": [\n" +
            "                                                {\n" +
            "                                                    \"node\": {\n" +
            "                                                        \"id\": \"4d85165f-0e99-4d45-bdcc-6b6bf4577f27\",\n" +
            "                                                        \"version\": \"3.3.0\",\n" +
            "                                                        \"commit\": \"67ee4ac34b0f04a92d4ae11011920328fdb830df\",\n" +
            "                                                        \"gitTag\": \"v3.3.0\"\n" +
            "                                                    }\n" +
            "                                                }\n" +
            "                                            ]\n" +
            "                                        }\n" +
            "                                    }\n" +
            "                                }\n" +
            "                            ]\n" +
            "                        }\n" +
            "                    }\n" +
            "                }\n" +
            "            ]\n" +
            "        }\n" +
            "    }\n" +
            "}";

    @Test
    void moduleApiGetTestStep1() {
        wireMockServer.resetAll();
        
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(not(containing("module(filter: \"name==vpc;provider==aws\")")))
                .willReturn(aResponse()
                        .withStatus(HttpStatus.SC_OK)
                        .withBody(ORGANIZATION_SEARCH_BODY)));

        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("provider"))
                .willReturn(aResponse()
                        .withStatus(HttpStatus.SC_OK)
                        .withBody(MODULE_SEARCH_BODY)));

        when()
                .get("/terraform/modules/v1/aws/vpc/aws/versions")
                .then()
                .log().all()
                .body("modules",hasSize(1))
                .body("modules[0].versions",hasSize(1))
                .body("modules[0].versions[0].version", org.hamcrest.Matchers.equalTo("3.3.0"))
                .log().all()
                .statusCode(HttpStatus.SC_OK);
    }

    @Autowired
    ModuleService moduleService;

    @Test
    void versionsThatAreRemovedOrDoNotExistAreRefused() {
        wireMockServer.resetAll();
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("version==3.3.0\""))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(MODULE_SEARCH_BODY
                        .replace("\"gitTag\"", "\"status\": \"removed\", \"gitTag\""))));
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("version==3.4.0\""))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(MODULE_SEARCH_BODY
                        .replace("\"version\": \"3.3.0\"", "\"version\": \"3.4.0\", \"status\": \"deprecated\""))));
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("version==3.5.0\""))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(MODULE_WITHOUT_VERSIONS_BODY)));

        assertTrue(moduleService.isVersionRemoved("aws", "vpc", "aws", "3.3.0"));
        assertFalse(moduleService.isVersionRemoved("aws", "vpc", "aws", "3.4.0"));
        assertTrue(moduleService.isVersionRemoved("aws", "vpc", "aws", "3.5.0"));
        // Anything that could change the RSQL filter is refused without asking the API.
        assertTrue(moduleService.isVersionRemoved("aws", "vpc", "aws", "3.3.0;status==active,version==x"));
        wireMockServer.verify(3, postRequestedFor(urlPathEqualTo(GRAPHQL_ENDPOINT)));
    }

    private void stubModuleVersions() {
        wireMockServer.resetAll();
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(not(containing("module(filter: \"name==vpc;provider==aws\")")))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(ORGANIZATION_SEARCH_BODY)));
        stubFor(post(urlPathEqualTo(GRAPHQL_ENDPOINT))
                .withRequestBody(containing("provider"))
                .willReturn(aResponse().withStatus(HttpStatus.SC_OK).withBody(MODULE_SEARCH_BODY)));
    }

    @Test
    void moduleVersionsHaveEtagAndReturn304() {
        stubModuleVersions();

        io.restassured.response.Response first = when().get("/terraform/modules/v1/aws/vpc/aws/versions");
        first.then().statusCode(HttpStatus.SC_OK)
                .header("ETag", notNullValue())
                .header("Cache-Control", containsString("private"))
                .header("Cache-Control", containsString("no-cache"))
                .header("Vary", containsString("Authorization"));

        io.restassured.RestAssured.given().header("If-None-Match", first.getHeader("ETag"))
                .get("/terraform/modules/v1/aws/vpc/aws/versions")
                .then().statusCode(HttpStatus.SC_NOT_MODIFIED).body(emptyOrNullString());
        io.restassured.RestAssured.given().header("If-None-Match", "\"stale\"")
                .get("/terraform/modules/v1/aws/vpc/aws/versions")
                .then().statusCode(HttpStatus.SC_OK);
    }

    private static final String MODULE_WITHOUT_VERSIONS_BODY = """
            {"data":{"organization":{"edges":[{"node":{"id":"3a130a1c-d96f-4f99-83b8-58d472567e3a","name":"aws","module":{"edges":[
              {"node":{"id":"25778e8a-6989-4792-9f38-17bb3f09543b","name":"vpc","provider":"aws","version":{"edges":[]}}}
            ]}}}]}}}
            """;
}
