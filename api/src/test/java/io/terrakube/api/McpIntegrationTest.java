package io.terrakube.api;

import io.restassured.response.Response;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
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
    private static final String ORIGIN = "https://" + HOST;

    String prefix() {
        return "";
    }
    private static final String ITEM_IDS = "result.structuredContent.items.id";
    private static final String CALLBACK = "http://127.0.0.1:32133/callback";
    private static final String COOKIE = "__Host-tk_mcp";

    private Response call(String token, String method, Map<String,Object> params) {
        return given().header("Host",HOST).header("Authorization","Bearer " + token)
            .contentType("application/json").accept("application/json, text/event-stream")
            .body(Map.of("jsonrpc","2.0","id",1,"method",method,"params",params)).post(prefix() + "/mcp");
    }

    @Test
    void discovery() {
        String path = prefix() + "/mcp";
        String resource = ORIGIN + path;
        String broker = ORIGIN + prefix() + "/mcp-oauth";
        String metadata = "/.well-known/oauth-protected-resource" + path;
        String challenge = given().header("Host",HOST).post(path).then().statusCode(401)
            .extract().header("WWW-Authenticate");
        assertThat(challenge).contains("resource_metadata=\"" + ORIGIN + metadata + "\"");
        var protectedResource = given().header("Host",HOST).get(metadata).then().statusCode(200)
            .extract().jsonPath();
        assertThat(protectedResource.getString("resource")).isEqualTo(resource);
        assertThat(protectedResource.getList("authorization_servers")).containsExactly(resource);
        var server = given().header("Host",HOST).get("/.well-known/oauth-authorization-server" + path)
            .then().statusCode(200).extract().jsonPath();
        assertThat(server.getString("issuer")).isEqualTo(resource);
        assertThat(server.getString("registration_endpoint")).isEqualTo(broker + "/register");
        assertThat(server.getString("authorization_endpoint")).isEqualTo(broker + "/authorize");
        assertThat(server.getString("token_endpoint")).isEqualTo(broker + "/token");
        assertThat(server.getString("revocation_endpoint")).isEqualTo(broker + "/revoke");
        String other = prefix().isEmpty() ? "/api/mcp" : "/mcp";
        given().header("Host",HOST).get("/.well-known/oauth-protected-resource" + other).then().statusCode(404);
        given().header("Host",HOST).get("/.well-known/oauth-authorization-server" + other).then().statusCode(404);
    }

    private void rejectedConsent(String cookie, String origin, String csrf) {
        var request = given().header("Host",HOST).cookie(COOKIE,cookie).redirects().follow(false);
        if (origin != null) request.header("Origin",origin);
        if (csrf != null) request.formParam("csrf",csrf);
        request.formParam("decision","approve").post(prefix() + "/mcp-oauth/consent").then().statusCode(400);
    }

    private record Login(String client, String accessToken, String refreshToken) {}

    private Login login() {
        String resource = ORIGIN + prefix() + "/mcp";
        String broker = ORIGIN + prefix() + "/mcp-oauth";
        var identity = new DexExchangeClient.Grant(new DexIdentity("test@terrakube.io","Test",List.of("TERRAKUBE_DEVELOPERS")),"subject","upstream");
        when(dex.buildAuthorizeRedirect(anyString(),anyString(),anyString(),eq(true))).thenAnswer(inv -> "https://dex.test/"+inv.getArgument(0));
        when(dex.exchange(anyString(),anyString(),anyString())).thenReturn(identity);
        when(dex.refresh("upstream")).thenReturn(identity);
        String client = given().header("Host",HOST).contentType("application/json")
            .body(Map.of("redirect_uris",List.of(CALLBACK))).post(prefix() + "/mcp-oauth/register").then()
            .statusCode(201).extract().path("client_id");
        String verifier = PkceUtil.generateCodeVerifier();
        var start = given().header("Host",HOST).redirects().follow(false).queryParams(Map.of("client_id",client,
            "redirect_uri",CALLBACK,"state","s","response_type","code","resource",resource,
            "code_challenge_method","S256","code_challenge",PkceUtil.codeChallengeS256(verifier)))
            .get(prefix() + "/mcp-oauth/authorize").then().statusCode(302).extract();
        var consent = given().header("Host",HOST).cookie(COOKIE,start.cookie(COOKIE))
            .queryParam("state",start.header("Location").substring("https://dex.test/".length()))
            .queryParam("code","dex").get(prefix() + "/mcp-oauth/callback").then().statusCode(200).extract();
        verify(dex).exchange(eq("dex"), anyString(), eq(broker + "/callback"));
        assertThat(consent.asString()).contains("action=\"" + broker + "/consent\"");
        String csrf = consent.asString().split("name=\"csrf\" value=\"")[1].split("\"")[0];
        String ticket = consent.cookie(COOKIE);
        rejectedConsent(ticket, ORIGIN, null);
        rejectedConsent(ticket, ORIGIN, "invalid");
        rejectedConsent(ticket, null, csrf);
        rejectedConsent(ticket, "https://other.example", csrf);
        var approved = given().header("Host",HOST).header("Origin","https://"+HOST).redirects().follow(false)
            .cookie(COOKIE,consent.cookie(COOKIE)).formParam("csrf",csrf).formParam("decision","approve")
            .post(prefix() + "/mcp-oauth/consent").then().statusCode(303).extract();
        rejectedConsent(ticket, ORIGIN, csrf);
        var form = Map.of("client_id",client,"redirect_uri",CALLBACK,"grant_type","authorization_code",
            "code",approved.header("Location").split("code=")[1],"code_verifier",verifier,"resource",resource);
        var issued = given().header("Host",HOST).formParams(form).post(prefix() + "/mcp-oauth/token").then().statusCode(200).extract();
        given().header("Host",HOST).formParams(form).post(prefix() + "/mcp-oauth/token").then().statusCode(400);
        return new Login(client, issued.path("access_token"), issued.path("refresh_token"));
    }

    @Test
    void jobsBeyondElidesDefaultPage() {
        String token = login().accessToken();
        var org = organizationRepository.findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();
        var workspace = new Workspace();
        workspace.setName(UUID.randomUUID().toString());
        workspace.setSource("https://example.com/test.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.2.5");
        workspace.setOrganization(org);
        workspaceRepository.saveAndFlush(workspace);
        List<Job> jobs = new ArrayList<>();
        try {
            for (int i = 0; i < 521; i++) {
                Job job = new Job();
                job.setWorkspace(workspace);
                job.setOrganization(org);
                job.setStatus(i == 10 ? JobStatus.failed : JobStatus.completed);
                jobs.add(job);
            }
            jobRepository.saveAllAndFlush(jobs);
            var ids = jobs.reversed().stream().filter(j -> j.getStatus() == JobStatus.completed)
                    .map(j -> String.valueOf(j.getId())).toList();
            var unfiltered = Map.of("workspaceId", workspace.getId().toString(), "offset", 500, "limit", 20);
            var page = call(token, "tools/call", Map.of("name", "list_jobs", "arguments", unfiltered));
            assertThat(page.jsonPath().<List<String>>get(ITEM_IDS))
                    .isEqualTo(jobs.reversed().subList(500, 520).stream().map(j -> String.valueOf(j.getId())).toList());
            for (int offset : List.of(500, 490, 510, 520)) {
                var args = Map.of("workspaceId", workspace.getId().toString(), "status", "completed",
                        "offset", offset, "limit", 20);
                var response = call(token, "tools/call", Map.of("name", "list_jobs", "arguments", args));
                assertThat(response.jsonPath().<List<String>>get(ITEM_IDS))
                        .as("offset %d", offset).isEqualTo(ids.subList(offset, Math.min(offset + 20, ids.size())));
            }
        } finally {
            jobRepository.deleteAllInBatch(jobs);
            workspaceRepository.delete(workspace);
        }
    }

    @Test
    void revocationIsIdempotentAndInvalidatesTheSession() {
        Login login = login();
        for (String token : List.of(login.refreshToken(), login.refreshToken(), login.accessToken())) {
            given().header("Host", HOST).formParam("token", token)
                    .post(prefix() + "/mcp-oauth/revoke").then().statusCode(200);
        }
        call(login.accessToken(), "tools/list", Map.of()).then().statusCode(401)
                .header("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer "));
    }

    @Test
    void brokerAndServlet() {
        Login login = login();
        String token = login.accessToken();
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
        assertThat(call(token,"tools/call",workspaces).jsonPath().<List<String>>get(ITEM_IDS))
            .isEqualTo(nativeIds);
        var outsider = new DexExchangeClient.Grant(new DexIdentity("test@terrakube.io","Test",List.of("UNASSIGNED")),"subject","rotated");
        when(dex.refresh("upstream")).thenReturn(outsider);
        var refresh = Map.of("client_id",login.client(),"grant_type","refresh_token","refresh_token",login.refreshToken());
        String rotated = given().header("Host",HOST).formParams(refresh).post(prefix() + "/mcp-oauth/token").then()
            .statusCode(200).extract().path("access_token");
        assertThat(call(rotated,"tools/call",args).asString()).doesNotContain(simple);
        assertThat(call(rotated,"tools/call",workspaces).asString()).doesNotContain(nativeIds.toArray(String[]::new));
        given().header("Host",HOST).formParams(refresh).post(prefix() + "/mcp-oauth/token").then().statusCode(400);
        call(token,"tools/list",Map.of()).then().statusCode(401);
    }
}
