package io.terrakube.api;

import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.when;

/** GHSA-3gxq-4hpv-r8g2: the public OAuth callback connects a VCS only with a state issued to one of its managers. */
@TestPropertySource(properties = {"io.terrakube.ui.url=https://terrakube.test", "io.terrakube.vcs.allow-http-loopback=true"})
class VcsOAuthCallbackTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String OTHER_ORGANIZATION_ID = "f5365c9e-bc11-4781-b649-45a281ccdd4a";

    @Autowired
    private VcsRepository vcsRepository;

    @Autowired
    private OrganizationRepository organizationRepository;

    @Autowired
    private TeamRepository teamRepository;

    private Vcs vcs;
    private final List<Vcs> otherConnections = new ArrayList<>();
    private final List<Team> teams = new ArrayList<>();

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        wireMockServer.resetAll();
        wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlPathEqualTo("/login/oauth/access_token"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"gho_from_code\",\"token_type\":\"bearer\",\"scope\":\"repo\"}")));

        vcs = vcsRepository.save(newConnection(ORGANIZATION_ID, UUID.randomUUID().toString()));
    }

    @AfterEach
    void cleanup() {
        vcsRepository.deleteById(vcs.getId());
        otherConnections.forEach(other -> vcsRepository.deleteById(other.getId()));
        teamRepository.deleteAll(teams);
    }

    private Vcs newConnection(String organizationId, String callback) {
        Vcs pending = new Vcs();
        pending.setName("oauth-state-" + UUID.randomUUID());
        pending.setDescription("OAuth state test");
        pending.setVcsType(VcsType.GITHUB);
        pending.setClientId("client-id");
        pending.setClientSecret("client-secret");
        pending.setCallback(callback);
        pending.setEndpoint(wireMockServer.baseUrl());
        pending.setRedirectUrl("https://terrakube.test/organizations/" + organizationId + "/settings/vcs");
        pending.setStatus(VcsStatus.PENDING);
        pending.setOrganization(organizationRepository.findById(UUID.fromString(organizationId)).orElseThrow());
        return pending;
    }

    // Saved straight to the database, as rows written before callback ids were checked.
    private Vcs otherConnection(String organizationId, String callback) {
        Vcs other = vcsRepository.save(newConnection(organizationId, callback));
        otherConnections.add(other);
        return other;
    }

    // A custom-role team with every permission flag set explicitly.
    private String tokenForTeam(String organizationId, boolean manageVcs, boolean manageWorkspace) {
        Team team = new Team();
        team.setName("OAUTH_STATE_TEAM_" + UUID.randomUUID());
        team.setOrganization(organizationRepository.findById(UUID.fromString(organizationId)).orElseThrow());
        team.setRole("custom");
        team.setManageState(false);
        team.setManageCollection(false);
        team.setManageJob(false);
        team.setManageWorkspace(manageWorkspace);
        team.setManageModule(false);
        team.setManageProvider(false);
        team.setManageVcs(manageVcs);
        team.setManageTemplate(false);
        team.setManagePolicies(false);
        team.setPlanJob(false);
        team.setApproveJob(false);
        team.setDestroyJob(false);
        teams.add(teamRepository.saveAndFlush(team));
        return generatePAT(team.getName());
    }

    private void assertNotConnected(Vcs connection) {
        Vcs unchanged = vcsRepository.findById(connection.getId()).orElseThrow();
        assertNull(unchanged.getAccessToken());
        assertEquals(VcsStatus.PENDING, unchanged.getStatus());
    }

    @Test
    void aCodeWithoutAStateIsRefusedAndChangesNothing() {
        callback("attacker-code", null).statusCode(HttpStatus.FORBIDDEN.value());
        callback("attacker-code", "made-up-state").statusCode(HttpStatus.FORBIDDEN.value());
        given().redirects().follow(false).queryParam("code", "x").queryParam("state", "y")
                .when().get("/callback/v1/vcs/" + UUID.randomUUID())
                .then().statusCode(HttpStatus.FORBIDDEN.value());

        Vcs unchanged = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertNull(unchanged.getAccessToken());
        assertEquals(VcsStatus.PENDING, unchanged.getStatus());
        wireMockServer.verify(0, postRequestedFor(urlPathEqualTo("/login/oauth/access_token")));
    }

    @Test
    void onlyAVcsManagerGetsAState() {
        issueState("FAKE_DEVELOPERS").statusCode(HttpStatus.FORBIDDEN.value());
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .post("/vcs/v1/not-a-uuid/oauth-state")
                .then()
                .statusCode(HttpStatus.FORBIDDEN.value());
        issueState("TERRAKUBE_DEVELOPERS").statusCode(HttpStatus.OK.value());
    }

    @Test
    void workspaceManagersOtherOrganizationsAndInternalTokensGetNoState() {
        String workspaceManager = tokenForTeam(ORGANIZATION_ID, false, true);
        String otherOrganizationVcsManager = tokenForTeam(OTHER_ORGANIZATION_ID, true, true);
        for (String token : new String[] { workspaceManager, otherOrganizationVcsManager, generateSystemToken(),
                generateExecutorToken(), generateRegistryToken() }) {
            issueStateWith(token).statusCode(HttpStatus.FORBIDDEN.value());
        }
        assertNull(vcsRepository.findById(vcs.getId()).orElseThrow().getOauthStateHash());
        issueStateWith(tokenForTeam(ORGANIZATION_ID, true, false)).statusCode(HttpStatus.OK.value());
    }

    @Test
    void aStateOnlyConnectsTheConnectionItWasIssuedFor() {
        Vcs sibling = otherConnection(ORGANIZATION_ID, UUID.randomUUID().toString());
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callbackTo(sibling.getCallback(), "code-1", state).statusCode(HttpStatus.FORBIDDEN.value());
        callbackTo(sibling.getId().toString(), "code-1", state).statusCode(HttpStatus.FORBIDDEN.value());
        assertNotConnected(sibling);
        wireMockServer.verify(0, postRequestedFor(urlPathEqualTo("/login/oauth/access_token")));

        // Trying it elsewhere does not use it up.
        callback("code-1", state).statusCode(HttpStatus.FOUND.value());
    }

    @Test
    void aCallbackIdCopiedByAnotherConnectionNeitherBreaksNorTakesOverTheCallback() {
        Vcs copy = otherConnection(OTHER_ORGANIZATION_ID, vcs.getCallback());
        String copyState = issueStateFor(copy, tokenForTeam(OTHER_ORGANIZATION_ID, true, false)).extract().path("state");
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callback("code-1", state).statusCode(HttpStatus.FOUND.value());
        assertEquals("gho_from_code", vcsRepository.findById(vcs.getId()).orElseThrow().getAccessToken());
        assertNotConnected(copy);
        assertEquals(VcsOAuthStateService.hash(copyState), vcsRepository.findById(copy.getId()).orElseThrow().getOauthStateHash());

        // The other connection's own state, on the same path, connects that connection and leaves this one alone.
        Vcs before = vcsRepository.findById(vcs.getId()).orElseThrow();
        callback("code-2", copyState).statusCode(HttpStatus.FOUND.value());
        assertEquals(VcsStatus.COMPLETED, vcsRepository.findById(copy.getId()).orElseThrow().getStatus());
        assertEquals(before.getAccessToken(), vcsRepository.findById(vcs.getId()).orElseThrow().getAccessToken());
    }

    @Test
    void aCallbackIdEqualToAnotherConnectionsIdDoesNotShadowIt() {
        vcs.setCallback(null);
        vcs = vcsRepository.save(vcs);
        Vcs shadow = otherConnection(OTHER_ORGANIZATION_ID, vcs.getId().toString());
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callbackTo(vcs.getId().toString(), "code-1", state).statusCode(HttpStatus.FOUND.value());
        assertEquals("gho_from_code", vcsRepository.findById(vcs.getId()).orElseThrow().getAccessToken());
        assertNotConnected(shadow);
    }

    @Test
    void aCallbackIdInUseCannotBeSet() {
        Vcs sibling = otherConnection(ORGANIZATION_ID, UUID.randomUUID().toString());
        for (String taken : new String[] { vcs.getCallback(), vcs.getId().toString() }) {
            patchVcs(ORGANIZATION_ID, sibling, generatePAT("TERRAKUBE_DEVELOPERS"), "callback", taken)
                    .statusCode(HttpStatus.CONFLICT.value());
        }
        assertEquals(sibling.getCallback(), vcsRepository.findById(sibling.getId()).orElseThrow().getCallback());

        patchVcs(ORGANIZATION_ID, sibling, generatePAT("TERRAKUBE_DEVELOPERS"), "callback", UUID.randomUUID().toString())
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void aManagerInAnotherOrganizationCannotCopyACallbackId() {
        Vcs theirs = otherConnection(OTHER_ORGANIZATION_ID, UUID.randomUUID().toString());
        String otherManager = tokenForTeam(OTHER_ORGANIZATION_ID, true, false);

        patchVcs(OTHER_ORGANIZATION_ID, theirs, otherManager, "callback", vcs.getCallback())
                .statusCode(HttpStatus.CONFLICT.value());

        given()
                .headers("Authorization", "Bearer " + otherManager, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"vcs\",\"attributes\":{\"name\":\"copy-" + UUID.randomUUID()
                        + "\",\"description\":\"copy\",\"vcsType\":\"GITHUB\",\"clientId\":\"c\",\"clientSecret\":\"s\",\"callback\":\""
                        + vcs.getCallback() + "\"}}}")
                .when()
                .post("/api/v1/organization/" + OTHER_ORGANIZATION_ID + "/vcs")
                .then()
                .statusCode(HttpStatus.CONFLICT.value());
    }

    @Test
    void aConnectionThatAlreadySharesItsCallbackIdStaysEditable() {
        otherConnection(OTHER_ORGANIZATION_ID, vcs.getCallback());

        patchVcs(ORGANIZATION_ID, vcs, generatePAT("TERRAKUBE_DEVELOPERS"), "description", "renamed")
                .statusCode(HttpStatus.NO_CONTENT.value());
        assertEquals("renamed", vcsRepository.findById(vcs.getId()).orElseThrow().getDescription());
    }

    @Test
    void connectionsThatDoNotUseOAuthGetNoStateAndIgnoreTheCallback() {
        for (VcsConnectionType connectionType : new VcsConnectionType[] { VcsConnectionType.STANDALONE,
                VcsConnectionType.OAUTH }) {
            Vcs connection = vcsRepository.findById(vcs.getId()).orElseThrow();
            connection.setConnectionType(connectionType);
            connection.setVcsType(connectionType == VcsConnectionType.OAUTH ? VcsType.AZURE_SP_MI : VcsType.GITHUB);
            vcsRepository.save(connection);

            issueState("TERRAKUBE_DEVELOPERS").statusCode(HttpStatus.BAD_REQUEST.value());

            // Even with a state in place, the callback leaves such a connection alone.
            Vcs planted = vcsRepository.findById(vcs.getId()).orElseThrow();
            planted.setOauthStateHash(VcsOAuthStateService.hash("planted"));
            planted.setOauthStateExpiration(new Date(System.currentTimeMillis() + 60_000));
            vcsRepository.save(planted);
            callback("code-1", "planted").statusCode(HttpStatus.FORBIDDEN.value());
            assertNotConnected(vcs);
        }
        wireMockServer.verify(0, postRequestedFor(urlPathEqualTo("/login/oauth/access_token")));
    }

    @Test
    void publicConnectionsGetNoState() {
        Vcs connection = vcsRepository.findById(vcs.getId()).orElseThrow();
        connection.setVcsType(VcsType.PUBLIC);
        vcsRepository.save(connection);

        issueState("TERRAKUBE_DEVELOPERS").statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void aCodeGitLabRefusesMarksAPendingConnectionAsFailed() {
        Vcs gitlab = vcsRepository.findById(vcs.getId()).orElseThrow();
        gitlab.setVcsType(VcsType.GITLAB);
        vcsRepository.save(gitlab);
        wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlPathEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(400).withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"invalid_grant\"}")));
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callback("bad-code", state).statusCode(HttpStatus.BAD_GATEWAY.value());

        Vcs after = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertNull(after.getAccessToken());
        assertEquals(VcsStatus.ERROR, after.getStatus());
    }

    @Test
    void aCallbackWithNeitherCodeNorStateDoesNothing() {
        given().redirects().follow(false)
                .when().get("/callback/v1/vcs/" + vcs.getCallback())
                .then().statusCode(HttpStatus.OK.value());
        assertNotConnected(vcs);
    }

    @Test
    void aRefusedCodeKeepsAWorkingConnection() {
        Vcs connected = vcsRepository.findById(vcs.getId()).orElseThrow();
        connected.setAccessToken("existing-token");
        connected.setStatus(VcsStatus.COMPLETED);
        vcsRepository.save(connected);
        wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlPathEqualTo("/login/oauth/access_token"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"bad_verification_code\"}")));
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callback("bad-code", state).statusCode(HttpStatus.BAD_GATEWAY.value());

        Vcs after = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertEquals("existing-token", after.getAccessToken());
        assertEquals(VcsStatus.COMPLETED, after.getStatus());
    }

    @Test
    void aRefusedCodeMarksAPendingConnectionAsFailed() {
        wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlPathEqualTo("/login/oauth/access_token"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"bad_verification_code\"}")));
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callback("bad-code", state).statusCode(HttpStatus.BAD_GATEWAY.value());

        Vcs after = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertNull(after.getAccessToken());
        assertEquals(VcsStatus.ERROR, after.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"apiUrl,https://changed.example.org", "endpoint,https://changed.example.org",
            "clientId,changed", "clientSecret,changed", "callback,changed", "redirectUrl,https://terrakube.test/settings"})
    void onlyOAuthSettingsChangesInvalidatePendingConnect(String attribute, String value) {
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        patchVcs(ORGANIZATION_ID, vcs, token, "description", "renamed")
                .statusCode(HttpStatus.NO_CONTENT.value());
        assertEquals(VcsOAuthStateService.hash(state), vcsRepository.findById(vcs.getId()).orElseThrow().getOauthStateHash());
        patchVcs(ORGANIZATION_ID, vcs, token, attribute, value)
                .statusCode(HttpStatus.NO_CONTENT.value());
        Vcs edited = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertNull(edited.getOauthStateHash());
        assertNull(edited.getOauthStateExpiration());
        callback("code-1", state).statusCode(HttpStatus.FORBIDDEN.value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "apiUrl", "redirectUrl"})
    void rejectsInvalidProviderUrlsOnCreateAndUpdate(String field) {
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        String name = "invalid-" + UUID.randomUUID();
        given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("""
                        {"data":{"type":"vcs","attributes":{"name":"%s","description":"URL validation",
                        "vcsType":"GITHUB","clientId":"test","clientSecret":"test","%s":"javascript:void(0)"}}}
                        """.formatted(name, field))
                .post("/api/v1/organization/" + ORGANIZATION_ID + "/vcs")
                .then().statusCode(HttpStatus.BAD_REQUEST.value());
        patchVcs(ORGANIZATION_ID, vcs, token, field, "javascript:void(0)")
                .statusCode(HttpStatus.BAD_REQUEST.value());
        Vcs stored = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertEquals(wireMockServer.baseUrl(), stored.getEndpoint());
        assertNull(stored.getApiUrl());
        assertEquals(vcs.getRedirectUrl(), stored.getRedirectUrl());
    }

    @Test
    void aDifferentHttpsOriginCannotBeSavedAsTheReturnUrl() {
        patchVcs(ORGANIZATION_ID, vcs, generatePAT("TERRAKUBE_DEVELOPERS"),
                "redirectUrl", "https://other.example.org/settings").statusCode(HttpStatus.BAD_REQUEST.value());
        assertEquals(vcs.getRedirectUrl(), vcsRepository.findById(vcs.getId()).orElseThrow().getRedirectUrl());
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "apiUrl", "redirectUrl"})
    void invalidLegacyUrlsCannotStartOrFinishConnect(String field) {
        String state = issueState("TERRAKUBE_DEVELOPERS").statusCode(200).extract().path("state");
        Vcs legacy = vcsRepository.findById(vcs.getId()).orElseThrow();
        switch (field) {
            case "endpoint" -> legacy.setEndpoint("http://git.example.org");
            case "apiUrl" -> legacy.setApiUrl("/relative");
            case "redirectUrl" -> legacy.setRedirectUrl("https://other.example.org/settings");
        }
        vcsRepository.save(legacy);
        issueState("TERRAKUBE_DEVELOPERS").statusCode(HttpStatus.BAD_REQUEST.value());
        assertEquals(VcsOAuthStateService.hash(state), vcsRepository.findById(vcs.getId()).orElseThrow().getOauthStateHash());
        var refused = callback("code", state).statusCode(HttpStatus.BAD_REQUEST.value());
        assertNull(refused.extract().header("Location"));
        callback("code", state).statusCode(HttpStatus.FORBIDDEN.value());
        wireMockServer.verify(0, postRequestedFor(urlPathEqualTo("/login/oauth/access_token")));
        assertNotConnected(vcs);
    }

    @Test
    void blankBaseUrlsSelectTheProviderDefaults() {
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        patchVcs(ORGANIZATION_ID, vcs, token, "apiUrl", "   ").statusCode(204);
        patchVcs(ORGANIZATION_ID, vcs, token, "endpoint", "").statusCode(204);
        Vcs stored = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertNull(stored.getEndpoint());
        assertNull(stored.getApiUrl());
    }

    @Test
    void blankReturnUrlCompletesWithoutARedirect() {
        patchVcs(ORGANIZATION_ID, vcs, generatePAT("TERRAKUBE_DEVELOPERS"), "redirectUrl", " ").statusCode(204);
        String state = issueState("TERRAKUBE_DEVELOPERS").statusCode(200).extract().path("state");
        var connected = callback("code", state).statusCode(HttpStatus.OK.value());
        assertNull(connected.extract().header("Location"));
        assertEquals(VcsStatus.COMPLETED, vcsRepository.findById(vcs.getId()).orElseThrow().getStatus());
    }

    @Test
    void aDeclinedAuthorizationUsesUpTheState() {
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        given().redirects().follow(false).queryParam("error", "access_denied").queryParam("state", state)
                .when().get("/callback/v1/vcs/" + vcs.getCallback())
                .then().statusCode(HttpStatus.BAD_REQUEST.value());

        assertNull(vcsRepository.findById(vcs.getId()).orElseThrow().getOauthStateHash());
        callback("code-1", state).statusCode(HttpStatus.FORBIDDEN.value());
        assertNotConnected(vcs);
    }

    @Test
    void aStateIssuedToAManagerConnectsOnce() {
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        callback("code-1", state)
                .statusCode(HttpStatus.FOUND.value())
                .header("location", equalTo(vcs.getRedirectUrl()));
        Vcs connected = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertEquals("gho_from_code", connected.getAccessToken());
        assertEquals(VcsStatus.COMPLETED, connected.getStatus());
        assertNull(connected.getOauthStateHash());

        // The same state cannot connect the VCS again, for example with someone else's code.
        callback("code-2", state).statusCode(HttpStatus.FORBIDDEN.value());
        wireMockServer.verify(1, postRequestedFor(urlPathEqualTo("/login/oauth/access_token")));
    }

    @Test
    void aConnectionWithoutACustomCallbackConnectsThroughItsId() {
        vcs.setCallback(null);
        vcs = vcsRepository.save(vcs);
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");

        given().redirects().follow(false).queryParam("code", "code-1").queryParam("state", state)
                .when().get("/callback/v1/vcs/" + vcs.getId())
                .then().statusCode(HttpStatus.FOUND.value());
        assertEquals("gho_from_code", vcsRepository.findById(vcs.getId()).orElseThrow().getAccessToken());
    }

    @Test
    void issuingAStateLeavesTheStoredTokenAlone() {
        Vcs connected = vcsRepository.findById(vcs.getId()).orElseThrow();
        connected.setAccessToken("existing-token");
        connected.setStatus(VcsStatus.COMPLETED);
        vcsRepository.save(connected);

        issueState("TERRAKUBE_DEVELOPERS").statusCode(HttpStatus.OK.value());

        Vcs after = vcsRepository.findById(vcs.getId()).orElseThrow();
        assertEquals("existing-token", after.getAccessToken());
        assertEquals(VcsStatus.COMPLETED, after.getStatus());
    }

    @Test
    void anExpiredStateIsRefused() {
        String state = issueState("TERRAKUBE_DEVELOPERS").extract().path("state");
        Vcs issued = vcsRepository.findById(vcs.getId()).orElseThrow();
        issued.setOauthStateExpiration(new Date(System.currentTimeMillis() - 1000));
        vcsRepository.save(issued);

        callback("code-1", state).statusCode(HttpStatus.FORBIDDEN.value());
        assertNull(vcsRepository.findById(vcs.getId()).orElseThrow().getAccessToken());
    }

    private io.restassured.response.ValidatableResponse issueState(String group) {
        return issueStateWith(generatePAT(group));
    }

    private io.restassured.response.ValidatableResponse issueStateWith(String token) {
        return issueStateFor(vcs, token);
    }

    private io.restassured.response.ValidatableResponse issueStateFor(Vcs connection, String token) {
        return given()
                .headers("Authorization", "Bearer " + token)
                .when()
                .post("/vcs/v1/" + connection.getId() + "/oauth-state")
                .then();
    }

    private io.restassured.response.ValidatableResponse callback(String code, String state) {
        return callbackTo(vcs.getCallback(), code, state);
    }

    private io.restassured.response.ValidatableResponse callbackTo(String callbackOrId, String code, String state) {
        var request = given().redirects().follow(false).queryParam("code", code);
        if (state != null) {
            request = request.queryParam("state", state);
        }
        return request.when().get("/callback/v1/vcs/" + callbackOrId).then();
    }

    private io.restassured.response.ValidatableResponse patchVcs(String organizationId, Vcs connection, String token,
            String attribute, String value) {
        return given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"vcs\",\"id\":\"" + connection.getId()
                        + "\",\"attributes\":{\"" + attribute + "\":\"" + value + "\"}}}")
                .when()
                .patch("/api/v1/organization/" + organizationId + "/vcs/" + connection.getId())
                .then();
    }
}
