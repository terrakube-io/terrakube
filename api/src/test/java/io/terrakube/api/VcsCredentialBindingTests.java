package io.terrakube.api;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@TestPropertySource(properties = {"io.terrakube.ui.url=https://terrakube.test", "io.terrakube.vcs.allow-http-loopback=true"})
class VcsCredentialBindingTests extends ServerApplicationTests {
    private static final String ORG = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String API = "https://enterprise.example.org/api/v3";

    @Autowired
    private VcsRepository repository;
    @Autowired
    private OrganizationRepository organizations;
    private UUID id;
    private String authorization;

    @BeforeEach
    void connect() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        wireMockServer.resetAll();
        authorization = "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS");
        Vcs vcs = new Vcs();
        vcs.setOrganization(organizations.findById(UUID.fromString(ORG)).orElseThrow());
        vcs.setName("binding-" + UUID.randomUUID());
        vcs.setDescription("Connected provider");
        vcs.setCallback(UUID.randomUUID().toString());
        vcs.setRedirectUrl("https://terrakube.test/settings/vcs");
        vcs.setEndpoint(wireMockServer.baseUrl());
        vcs.setApiUrl(API);
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setClientId("client-id");
        vcs.setClientSecret("client-secret");
        vcs.setStatus(VcsStatus.COMPLETED);
        vcs.setAccessToken("stored-token");
        vcs.setRefreshToken("stored-refresh");
        vcs.setTokenExpiration(new Date(System.currentTimeMillis() + 60_000));
        var properties = new BeanWrapperImpl(vcs);
        if (properties.isWritableProperty("refreshClaim")) {
            properties.setPropertyValue("refreshClaim", "claim");
            properties.setPropertyValue("refreshAfter", new Date(System.currentTimeMillis() + 60_000));
            properties.setPropertyValue("refreshFailures", 1);
        }
        id = repository.save(vcs).getId();
    }

    @AfterEach
    void cleanup() {
        if (id != null) {
            repository.deleteById(id);
        }
    }

    private Vcs reload() {
        return repository.findById(id).orElseThrow();
    }

    private ValidatableResponse edit(Map<String, String> attributes) {
        return given().header("Authorization", authorization).contentType("application/vnd.api+json")
                .body(Map.of("data", Map.of("type", "vcs", "id", id.toString(), "attributes", attributes)))
                .patch("/api/v1/organization/" + ORG + "/vcs/" + id).then();
    }

    private String state() {
        return given().header("Authorization", authorization).post("/vcs/v1/" + id + "/oauth-state")
                .then().statusCode(200).extract().path("state");
    }

    private static boolean supportsOAuthState() {
        return new BeanWrapperImpl(new Vcs()).isReadableProperty("oauthStateHash");
    }

    private void assertDisconnected(Vcs edited) {
        assertEquals(VcsStatus.PENDING, edited.getStatus());
        assertNull(edited.getAccessToken());
        assertNull(edited.getRefreshToken());
        assertNull(edited.getTokenExpiration());
        var properties = new BeanWrapperImpl(edited);
        for (String name : new String[]{"refreshClaim", "refreshAfter", "refreshFailures", "oauthStateHash", "oauthStateExpiration"}) {
            if (properties.isReadableProperty(name)) {
                assertNull(properties.getPropertyValue(name), name);
            }
        }
    }

    @Test
    void changingApiUrlDisconnectsWithoutClearingTheEndpointSecret() {
        edit(Map.of("apiUrl", wireMockServer.baseUrl())).statusCode(204);
        Vcs edited = reload();
        assertEquals(wireMockServer.baseUrl(), edited.getApiUrl());
        assertEquals("client-secret", edited.getClientSecret());
        assertDisconnected(edited);
    }

    @Test
    @EnabledIf("supportsOAuthState")
    void changingApiUrlDisconnectsBeforeDiscoveryAndAllowsFreshConnect() {
        String previous = state();
        edit(Map.of("apiUrl", wireMockServer.baseUrl())).statusCode(204);
        Vcs edited = reload();
        assertDisconnected(edited);

        given().header("Authorization", authorization).get("/vcs/v1/" + id + "/groups").then().statusCode(422);
        wireMockServer.verify(0, getRequestedFor(anyUrl()));

        String callback = "/callback/v1/vcs/" + edited.getCallback();
        given().redirects().follow(false).queryParam("code", "old").queryParam("state", previous)
                .get(callback).then().statusCode(403);
        wireMockServer.stubFor(post(urlPathEqualTo("/login/oauth/access_token"))
                .willReturn(okJson("{\"access_token\":\"fresh-token\",\"token_type\":\"bearer\",\"scope\":\"repo\"}")));
        given().redirects().follow(false).queryParam("code", "new").queryParam("state", state())
                .get(callback).then().statusCode(302);
        assertEquals("fresh-token", reload().getAccessToken());
        assertEquals(VcsStatus.COMPLETED, reload().getStatus());
    }

    @Test
    void endpointChangeAlsoUnbindsTheClientSecret() {
        edit(Map.of("endpoint", "https://new.example.org")).statusCode(204);
        assertNull(reload().getClientSecret());
        assertDisconnected(reload());
        edit(Map.of("clientSecret", "replacement")).statusCode(204);
        assertEquals("replacement", reload().getClientSecret());
    }

    @Test
    void settingsFormCanResubmitUnchangedUrls() {
        if (supportsOAuthState()) {
            assertNotNull(state());
        }
        var before = new BeanWrapperImpl(reload());
        edit(Map.of("description", "renamed", "endpoint", wireMockServer.baseUrl(), "apiUrl", API)).statusCode(204);
        Vcs saved = reload();
        assertEquals("renamed", saved.getDescription());
        assertEquals("stored-token", saved.getAccessToken());
        assertEquals("stored-refresh", saved.getRefreshToken());
        if (supportsOAuthState()) {
            assertNotNull(before.getPropertyValue("oauthStateHash"));
            assertEquals(before.getPropertyValue("oauthStateHash"), new BeanWrapperImpl(saved).getPropertyValue("oauthStateHash"));
        }
        assertEquals(VcsStatus.COMPLETED, saved.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"OAUTH,endpoint", "OAUTH,apiUrl", "OAUTH,clientId", ",endpoint", ",apiUrl", ",clientId"})
    void legacyAppKeysPreventRedirectingCredentials(VcsConnectionType mode, String field) {
        Vcs legacy = reload();
        legacy.setConnectionType(mode);
        legacy.setPrivateKey("legacy-key");
        repository.save(legacy);
        edit(Map.of(field, "clientId".equals(field) ? "changed" : "https://new.example.org")).statusCode(400);
        Vcs saved = reload();
        assertEquals(wireMockServer.baseUrl(), saved.getEndpoint());
        assertEquals(API, saved.getApiUrl());
        assertEquals("client-id", saved.getClientId());
        assertEquals("legacy-key", saved.getPrivateKey());
        assertEquals("stored-token", saved.getAccessToken());
        assertEquals(VcsStatus.COMPLETED, saved.getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void endpointAndSecretEditsAreRejectedTogetherInEitherOrder(boolean endpointFirst) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (endpointFirst) {
            fields.put("endpoint", "https://new.example.org");
        }
        fields.put("clientSecret", "replacement");
        fields.put("endpoint", "https://new.example.org");
        edit(fields).statusCode(400);
        Vcs saved = reload();
        assertEquals(wireMockServer.baseUrl(), saved.getEndpoint());
        assertEquals("client-secret", saved.getClientSecret());
        assertEquals("stored-token", saved.getAccessToken());
    }

    @Test
    void aSecretCanBeRotatedWithAnUnchangedEndpoint() {
        edit(Map.of("endpoint", wireMockServer.baseUrl(), "clientSecret", "replacement")).statusCode(204);
        assertEquals("replacement", reload().getClientSecret());
        assertEquals("stored-token", reload().getAccessToken());
    }

    @Test
    void changingClientIdRequiresFreshAuthorization() {
        if (supportsOAuthState()) {
            assertNotNull(state());
        }
        edit(Map.of("clientId", "different-id")).statusCode(204);
        Vcs edited = reload();
        assertEquals("different-id", edited.getClientId());
        assertDisconnected(edited);
    }

    @Test
    void graphqlReturnsTheNewStatusInTheMutation() {
        String mutation = """
                mutation { organization(ids: ["%s"]) { edges { node {
                  vcs(op: UPDATE, data: [{id: "%s", apiUrl: "https://new.example.org/api"}]) {
                    edges { node { id status } }
                  }
                } } } }
                """.formatted(ORG, id);
        // Nested GraphQL mutations also require permission to update the owning organization.
        String admin = generatePAT("TERRAKUBE_ADMIN", "TERRAKUBE_DEVELOPERS");
        var response = given().header("Authorization", "Bearer " + admin).contentType("application/json")
                .body(Map.of("query", mutation)).post("/graphql/api/v1").then().statusCode(200).extract();
        assertNull(response.path("errors"), () -> response.path("errors[0].message"));
        assertEquals("PENDING", response.path("data.organization.edges[0].node.vcs.edges[0].node.status"));
        assertDisconnected(reload());
    }

    @ParameterizedTest
    @CsvSource({"vcsType,GITLAB", "connectionType,STANDALONE"})
    void providerAndAuthenticationModeCannotBeSwapped(String field, String value) {
        edit(Map.of(field, value)).statusCode(400);
        assertEquals(VcsType.GITHUB, reload().getVcsType());
        assertEquals(VcsConnectionType.OAUTH, reload().getConnectionType());
        assertEquals("stored-token", reload().getAccessToken());
    }

    @ParameterizedTest
    @CsvSource({"GITHUB,apiUrl", "GITLAB,endpoint"})
    void standaloneCredentialsStayOnTheirOriginalConnection(VcsType type, String field) {
        Vcs standalone = reload();
        standalone.setConnectionType(VcsConnectionType.STANDALONE);
        standalone.setVcsType(type);
        repository.save(standalone);
        edit(Map.of(field, "https://new.example.org")).statusCode(400);
        edit(Map.of("description", "renamed", "apiUrl", API)).statusCode(204);
        assertEquals(API, reload().getApiUrl());
        assertEquals(wireMockServer.baseUrl(), reload().getEndpoint());
        assertEquals("stored-token", reload().getAccessToken());
    }
}
