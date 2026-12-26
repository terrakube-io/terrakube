package io.terrakube.api;

import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;

class McpDisabledTest extends ServerApplicationTests {
    @Test
    void defaultConfigurationDoesNotExposeMcpOrItsBroker() {
        given().post("/mcp").then().statusCode(404);
        given().get("/.well-known/oauth-protected-resource/mcp").then().statusCode(404);
        given().get("/.well-known/oauth-authorization-server/mcp").then().statusCode(404);
        given().get("/.well-known/oauth-protected-resource/api/mcp").then().statusCode(404);
        given().get("/.well-known/oauth-authorization-server/api/mcp").then().statusCode(404);
        given().post("/mcp-oauth/register").then().statusCode(404);
        given().get("/mcp-oauth/authorize").then().statusCode(404);
        given().post("/mcp-oauth/token").then().statusCode(404);
    }
}
