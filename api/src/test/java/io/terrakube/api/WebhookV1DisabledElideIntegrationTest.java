package io.terrakube.api;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.Workspace;

@TestPropertySource(properties = { "io.terrakube.webhook.v1.disabled=true" })
class WebhookV1DisabledElideIntegrationTest extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String JSON_API_CONTENT_TYPE = "application/vnd.api+json";

    @Autowired
    private WebhookRepository webhookRepository;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    private final List<UUID> webhookIdsCreated = new ArrayList<>();
    private final List<UUID> workspaceIdsCreated = new ArrayList<>();

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        wireMockServer.resetAll();
    }

    @AfterEach
    void tearDown() {
        for (UUID webhookId : webhookIdsCreated) {
            webhookRepository.findById(webhookId).ifPresent(webhookRepository::delete);
        }
        webhookIdsCreated.clear();

        for (UUID workspaceId : workspaceIdsCreated) {
            workspaceRepository.findById(workspaceId).ifPresent(workspace -> {
                workspace.setDeleted(true);
                workspaceRepository.save(workspace);
            });
        }
        workspaceIdsCreated.clear();
    }

    @Test
    void postWithMigratedV2FalseForcesTrue() {
        String workspaceId = createWorkspace();
        UUID webhookId = UUID.randomUUID();
        webhookIdsCreated.add(webhookId);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", JSON_API_CONTENT_TYPE)
                .body("""
                        {
                          "data": {
                            "type": "webhook",
                            "id": "%s",
                            "attributes": {
                              "migratedV2": false
                            }
                          }
                        }
                        """.formatted(webhookId))
                .when()
                .post("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspaceId + "/webhook")
                .then()
                .statusCode(HttpStatus.CREATED.value());

        Webhook saved = webhookRepository.findById(webhookId).orElseThrow();
        assertTrue(saved.isMigratedV2());
        wireMockServer.verify(0, postRequestedFor(urlMatching(".*")));
    }

    @Test
    void patchMigratedV2FalseWithRemoteHookIdOnV2RowReturns400BeforeHookRegistration() {
        String workspaceId = createWorkspace();
        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId)).orElseThrow();
        Webhook webhook = new Webhook();
        webhook.setId(UUID.randomUUID());
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);
        webhook = webhookRepository.saveAndFlush(webhook);
        webhookIdsCreated.add(webhook.getId());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", JSON_API_CONTENT_TYPE)
                .body("""
                        {
                          "data": {
                            "type": "webhook",
                            "id": "%s",
                            "attributes": {
                              "remoteHookId": "x",
                              "migratedV2": false
                            }
                          }
                        }
                        """.formatted(webhook.getId()))
                .when()
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspaceId + "/webhook/" + webhook.getId())
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value());

        Webhook persisted = webhookRepository.findById(webhook.getId()).orElseThrow();
        assertTrue(persisted.isMigratedV2());
        assertEquals(null, persisted.getRemoteHookId());
        wireMockServer.verify(0, postRequestedFor(urlMatching(".*")));
    }

    @Test
    void patchUntouchedV1RowWhenV1DisabledReturns400() {
        String workspaceId = createWorkspace();
        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId)).orElseThrow();
        Webhook webhook = new Webhook();
        webhook.setId(UUID.randomUUID());
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);
        webhook = webhookRepository.saveAndFlush(webhook);
        webhookIdsCreated.add(webhook.getId());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", JSON_API_CONTENT_TYPE)
                .body("""
                        {
                          "data": {
                            "type": "webhook",
                            "id": "%s",
                            "attributes": {
                              "remoteHookId": "x"
                            }
                          }
                        }
                        """.formatted(webhook.getId()))
                .when()
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/workspace/" + workspaceId + "/webhook/" + webhook.getId())
                .then()
                .statusCode(HttpStatus.BAD_REQUEST.value());

        wireMockServer.verify(0, postRequestedFor(urlMatching(".*")));
    }

    private String createWorkspace() {
        String workspaceId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", JSON_API_CONTENT_TYPE)
                .body("""
                        {
                          "data": {
                            "type": "workspace",
                            "attributes": {
                              "name": "WebhookV1DisabledElide-%s",
                              "source": "https://github.com/acme/repo.git",
                              "branch": "main",
                              "terraformVersion": "1.0.11"
                            }
                          }
                        }
                        """.formatted(UUID.randomUUID()))
                .when()
                .post("/api/v1/organization/" + ORGANIZATION_ID + "/workspace")
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .extract()
                .path("data.id");

        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID))
                .orElseThrow(() -> new IllegalStateException("Organization not found"));

        Vcs vcs = new Vcs();
        vcs.setName("github-vcs-" + UUID.randomUUID());
        vcs.setDescription("Webhook v1 disabled test VCS");
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setApiUrl("http://localhost:" + wireMockServer.port());
        vcs.setAccessToken("token-123");
        vcs.setOrganization(organization);
        vcs = vcsRepository.saveAndFlush(vcs);

        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId)).orElseThrow();
        workspace.setVcs(vcs);
        workspaceRepository.saveAndFlush(workspace);

        workspaceIdsCreated.add(UUID.fromString(workspaceId));
        return workspaceId;
    }
}
