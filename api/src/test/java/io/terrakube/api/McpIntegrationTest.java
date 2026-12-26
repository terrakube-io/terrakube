package io.terrakube.api;

import io.restassured.response.Response;
import io.terrakube.api.plugin.token.login.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.util.*;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@TestPropertySource(properties = {"io.terrakube.mcp.enabled=true","logging.level.io.terrakube.api.plugin.mcp=DEBUG",
    "io.terrakube.mcp.secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
class McpIntegrationTest extends ServerApplicationTests {
    @MockitoBean DexExchangeClient dex;
    private static final String HOST = "localhost:8080";
    private static final String URL = "https://" + HOST + "/mcp";
    private static final String CALLBACK = "http://127.0.0.1:32133/callback";
    private static final String COOKIE = "__Host-tk_mcp";

    private Response call(String token, String method, Map<String,Object> params) {
        return given().header("Host",HOST).header("Authorization","Bearer " + token)
            .contentType("application/json").accept("application/json, text/event-stream")
            .body(Map.of("jsonrpc","2.0","id",1,"method",method,"params",params)).post("/mcp");
    }

    @Test
    void brokerAndServlet() {
        given().header("Host",HOST).post("/mcp").then().statusCode(401);
        var identity = new DexExchangeClient.Grant(new DexIdentity("test@terrakube.io","Test",List.of("TERRAKUBE_DEVELOPERS")),"subject","upstream");
        when(dex.buildAuthorizeRedirect(anyString(),anyString(),anyString(),eq(true))).thenAnswer(inv -> "https://dex.test/"+inv.getArgument(0));
        when(dex.exchange(anyString(),anyString(),anyString())).thenReturn(identity);
        when(dex.refresh("upstream")).thenReturn(identity);
        String client = given().header("Host",HOST).contentType("application/json")
            .body(Map.of("redirect_uris",List.of(CALLBACK))).post("/mcp-oauth/register").then()
            .statusCode(201).extract().path("client_id");
        String verifier = PkceUtil.generateCodeVerifier();
        var start = given().header("Host",HOST).redirects().follow(false).queryParams(Map.of("client_id",client,
            "redirect_uri",CALLBACK,"state","s","response_type","code","resource",URL,
            "code_challenge_method","S256","code_challenge",PkceUtil.codeChallengeS256(verifier)))
            .get("/mcp-oauth/authorize").then().statusCode(302).extract();
        var consent = given().header("Host",HOST).cookie(COOKIE,start.cookie(COOKIE))
            .queryParam("state",start.header("Location").substring("https://dex.test/".length()))
            .queryParam("code","dex").get("/mcp-oauth/callback").then().statusCode(200).extract();
        String csrf = consent.asString().split("name=\"csrf\" value=\"")[1].split("\"")[0];
        var approved = given().header("Host",HOST).header("Origin","https://"+HOST).redirects().follow(false)
            .cookie(COOKIE,consent.cookie(COOKIE)).formParam("csrf",csrf).formParam("decision","approve")
            .post("/mcp-oauth/consent").then().statusCode(303).extract();
        var form = Map.of("client_id",client,"redirect_uri",CALLBACK,"grant_type","authorization_code",
            "code",approved.header("Location").split("code=")[1],"code_verifier",verifier,"resource",URL);
        var issued = given().header("Host",HOST).formParams(form).post("/mcp-oauth/token").then().statusCode(200).extract();
        given().header("Host",HOST).formParams(form).post("/mcp-oauth/token").then().statusCode(400);
        String token = issued.path("access_token");
        given().auth().oauth2(token).get("/api/v1/organization").then().statusCode(401);
        call(generatePAT("TERRAKUBE_DEVELOPERS"),"tools/list",Map.of()).then().statusCode(401);
        call(token,"initialize",Map.of("protocolVersion","2025-06-18","capabilities",Map.of(),
            "clientInfo",Map.of("name","codex","version","test"))).then().statusCode(200);
        assertThat(call(token,"tools/list",Map.of()).asString()).contains("list_workspaces","get_step_log").doesNotContain("github_app_token");
        var args = Map.<String,Object>of("name","list_organizations","arguments",Map.of());
        assertThat(call(token,"tools/call",args).asString()).contains("simple").doesNotContain("isError\":true");
        String simple = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
        var workspaces = Map.<String,Object>of("name","list_workspaces","arguments",Map.of("organizationId",simple));
        String nativeToken = generatePAT("TERRAKUBE_DEVELOPERS");
        var nativeIds = given().auth().oauth2(nativeToken).get("/api/v1/organization/"+simple+"/workspace?sort=id&page[limit]=20")
            .then().statusCode(200).extract().<List<String>>path("data.id");
        assertThat(call(token,"tools/call",workspaces).jsonPath().<List<String>>get("result.structuredContent.items.id"))
            .isEqualTo(nativeIds);
        var outsider = new DexExchangeClient.Grant(new DexIdentity("test@terrakube.io","Test",List.of("UNASSIGNED")),"subject","rotated");
        when(dex.refresh("upstream")).thenReturn(outsider);
        var refresh = Map.of("client_id",client,"grant_type","refresh_token","refresh_token",issued.<String>path("refresh_token"));
        String rotated = given().header("Host",HOST).formParams(refresh).post("/mcp-oauth/token").then()
            .statusCode(200).extract().path("access_token");
        assertThat(call(rotated,"tools/call",args).asString()).doesNotContain(simple);
        assertThat(call(rotated,"tools/call",workspaces).asString()).doesNotContain(nativeIds.toArray(String[]::new));
        given().header("Host",HOST).formParams(refresh).post("/mcp-oauth/token").then().statusCode(400);
        call(token,"tools/list",Map.of()).then().statusCode(401);
    }
}
