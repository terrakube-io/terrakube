package io.terrakube.api;

import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.webhook.WebhookEventPathType;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;

@TestPropertySource(properties = "io.terrakube.webhook.v1.disabled=false")
class WebhookTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String ATOMIC_CONTENT_TYPE = "application/vnd.api+json;ext=\"https://jsonapi.org/ext/atomic\"";
    private static final String TEMPLATE_ID = "42201234-a5e2-4c62-b2fc-9729ca6b4515";

    @Autowired
    private WebhookRepository webhookRepository;

    @Autowired
    private WebhookEventRepository webhookEventRepository;

    private String workspaceIdCreated;
    private final List<UUID> webhookIdsCreated = new ArrayList<>();
    private final List<UUID> eventIdsCreated = new ArrayList<>();
    private final List<UUID> workspaceIdsCreated = new ArrayList<>();
    @Autowired
    private WorkspaceRepository workspaceRepository;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        wireMockServer.resetAll();
    }

    @org.junit.jupiter.api.AfterEach
    public void tearDown() {
        for (UUID eventId : eventIdsCreated) {
            webhookEventRepository.findById(eventId).ifPresent(webhookEventRepository::delete);
        }
        eventIdsCreated.clear();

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

        if (workspaceIdCreated != null) {
            workspaceRepository.findById(UUID.fromString(workspaceIdCreated)).ifPresent(workspace -> {
                workspace.setDeleted(true);
                workspaceRepository.save(workspace);
            });
            workspaceIdCreated = null;
        }
    }

    private record Trigger(String workspace, UUID webhook, UUID event) {}

    private Trigger createTrigger() {
        Trigger trigger = new Trigger(createWorkspace(), UUID.randomUUID(), UUID.randomUUID());
        webhookIdsCreated.add(trigger.webhook());
        eventIdsCreated.add(trigger.event());
        stubGithubWebhookCreation();
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", ATOMIC_CONTENT_TYPE, "Accept", ATOMIC_CONTENT_TYPE)
                .body(buildRequestBody(trigger.workspace(), trigger.webhook().toString(),
                        trigger.event().toString(), "bang/*", ""))
                .post("/api/v1/operations").then().statusCode(200);
        wireMockServer.resetRequests();
        return trigger;
    }

    private void assertUnchanged(Trigger trigger) {
        Webhook webhook = webhookRepository.findById(trigger.webhook()).orElseThrow();
        Assertions.assertEquals(UUID.fromString(trigger.workspace()), webhook.getWorkspace().getId());
        WebhookEvent event = webhookEventRepository.findById(trigger.event()).orElseThrow();
        Assertions.assertEquals(trigger.webhook(), event.getWebhook().getId());
        Assertions.assertEquals("bang/*", event.getPath());
        Assertions.assertTrue(wireMockServer.getAllServeEvents().isEmpty());
    }

    private void rejectMove(String relationship, String data) {
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":" + data + "}")
                .patch("/api/v1/" + relationship)
                .then().log().ifValidationFails().statusCode(400)
                .body(containsString("cannot be moved"));
    }

    @Test
    void workspaceCannotTakeAnotherWorkspacesWebhook() {
        Trigger source = createTrigger();
        String destination = createWorkspace();
        rejectMove("organization/" + ORGANIZATION_ID + "/workspace/" + destination + "/relationships/webhook",
                "{\"type\":\"webhook\",\"id\":\"" + source.webhook() + "\"}");
        assertUnchanged(source);
    }

    @Test
    void webhookCannotMoveToOccupiedWorkspace() {
        Trigger source = createTrigger();
        Trigger destination = createTrigger();
        rejectMove("webhook/" + source.webhook() + "/relationships/workspace",
                "{\"type\":\"workspace\",\"id\":\"" + destination.workspace() + "\"}");
        assertUnchanged(source);
        assertUnchanged(destination);
    }

    @Test
    void eventCannotMoveThroughEitherRelationship() {
        Trigger source = createTrigger();
        Trigger destination = createTrigger();
        rejectMove("webhook_event/" + source.event() + "/relationships/webhook",
                "{\"type\":\"webhook\",\"id\":\"" + destination.webhook() + "\"}");
        rejectMove("webhook/" + destination.webhook() + "/relationships/events",
                "[{\"type\":\"webhook_event\",\"id\":\"" + destination.event() + "\"},"
                        + "{\"type\":\"webhook_event\",\"id\":\"" + source.event() + "\"}]");
        assertUnchanged(source);
        assertUnchanged(destination);
    }

    @Test
    void atomicEventMoveRollsBackEarlierEdits() {
        Trigger source = createTrigger();
        Trigger destination = createTrigger();
        String body = """
                {"atomic:operations":[
                  {"op":"update","href":"/webhook_event/%1$s","data":{"type":"webhook_event","id":"%1$s",
                   "attributes":{"path":"changed/*"}}},
                  {"op":"update","href":"/webhook_event/%1$s","data":{"type":"webhook_event","id":"%1$s",
                   "relationships":{"webhook":{"data":{"type":"webhook","id":"%2$s"}}}}}
                ]}
                """.formatted(source.event(), destination.webhook());
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", ATOMIC_CONTENT_TYPE, "Accept", ATOMIC_CONTENT_TYPE)
                .body(body).post("/api/v1/operations").then().log().ifValidationFails()
                .statusCode(400).body(containsString("cannot be moved"));
        assertUnchanged(source);
        assertUnchanged(destination);
    }

    @Test
    void eventSettingsCanChangeWithSameWebhook() {
        Trigger source = createTrigger();
        String body = """
                {"data":{"type":"webhook_event","id":"%s","attributes":{"path":"changed/*"},
                  "relationships":{"webhook":{"data":{"type":"webhook","id":"%s"}}}}}
                """.formatted(source.event(), source.webhook());
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body(body).patch("/api/v1/webhook_event/" + source.event())
                .then().log().ifValidationFails().statusCode(204);
        WebhookEvent event = webhookEventRepository.findById(source.event()).orElseThrow();
        Assertions.assertEquals("changed/*", event.getPath());
        Assertions.assertEquals(source.webhook(), event.getWebhook().getId());
    }

    @Test
    void atomicReplacementCanCreateANewWebhook() {
        Trigger source = createTrigger();
        UUID replacement = UUID.randomUUID();
        webhookIdsCreated.add(replacement);
        String body = """
                {"atomic:operations":[
                  {"op":"remove","href":"/webhook/%s"},
                  {"op":"add","href":"/organization/%s/workspace/%s/webhook",
                   "data":{"type":"webhook","id":"%s","attributes":{"migratedV2":true}}}
                ]}
                """.formatted(source.webhook(), ORGANIZATION_ID, source.workspace(), replacement);
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", ATOMIC_CONTENT_TYPE, "Accept", ATOMIC_CONTENT_TYPE)
                .body(body).post("/api/v1/operations").then().log().ifValidationFails().statusCode(200);
        Assertions.assertFalse(webhookRepository.existsById(source.webhook()));
        Assertions.assertFalse(webhookEventRepository.existsById(source.event()));
        Assertions.assertEquals(UUID.fromString(source.workspace()),
                webhookRepository.findById(replacement).orElseThrow().getWorkspace().getId());
    }

    @Test
    void graphqlCannotMoveWebhookToEmptyWorkspace() {
        Trigger source = createTrigger();
        String mutation = """
                mutation { webhook(op: UPDATE, data: [{id: "%s", workspace: {id: "%s"}}]) {
                  edges { node { id } }
                } }
                """.formatted(source.webhook(), createWorkspace());
        given().headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/json")
                .body(Map.of("query", mutation))
                .post("/graphql/api/v1").then().log().ifValidationFails()
                .body("errors[0].message", containsString("cannot be moved"));
        assertUnchanged(source);
    }

    @Test
    void atomicCreateRejectsSecondWebhookForWorkspace() {
        workspaceIdCreated = createWorkspace();
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        UUID original = UUID.randomUUID();
        UUID duplicate = UUID.randomUUID();
        webhookIdsCreated.addAll(List.of(original, duplicate));
        Assertions.assertEquals(200, createWebhook(token, original));
        Assertions.assertEquals(409, createWebhook(token, duplicate));
        Assertions.assertTrue(webhookRepository.existsById(original));
        Assertions.assertFalse(webhookRepository.existsById(duplicate));
    }

    @Test
    void concurrentWebhookCreatesHaveOneWinner() throws Exception {
        workspaceIdCreated = createWorkspace();
        String token = generatePAT("TERRAKUBE_DEVELOPERS");
        webhookIdsCreated.addAll(List.of(UUID.randomUUID(), UUID.randomUUID()));
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = webhookIdsCreated.stream().map(id -> executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return createWebhook(token, id);
            })).toList();
            int first = results.getFirst().get(30, TimeUnit.SECONDS);
            int second = results.getLast().get(30, TimeUnit.SECONDS);
            Assertions.assertEquals(List.of(200, 409), List.of(first, second).stream().sorted().toList());
            Assertions.assertEquals(1, webhookRepository.findAllById(webhookIdsCreated).size());
        }
    }

    private int createWebhook(String token, UUID id) {
        String body = """
                {"atomic:operations":[{"op":"add","href":"/organization/%s/workspace/%s/webhook",
                  "data":{"type":"webhook","id":"%s","attributes":{"migratedV2":true}}}]}
                """.formatted(ORGANIZATION_ID, workspaceIdCreated, id);
        return given().headers("Authorization", "Bearer " + token, "Content-Type", ATOMIC_CONTENT_TYPE,
                        "Accept", ATOMIC_CONTENT_TYPE)
                .body(body).post("/api/v1/operations").statusCode();
    }

    @Test
    void createWebhookFromAtomicOperationsAfterCommit() {
        workspaceIdCreated = createWorkspace();
        String workspaceId = workspaceIdCreated;
        stubGithubWebhookCreation();

        String webhookId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        webhookIdsCreated.add(UUID.fromString(webhookId));
        eventIdsCreated.add(UUID.fromString(eventId));

        given()
                .headers(
                        "Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", ATOMIC_CONTENT_TYPE,
                        "Accept", ATOMIC_CONTENT_TYPE
                )
                .body(buildRequestBody(workspaceId, webhookId, eventId, "bang/*", "\"pathType\": \"PATTERN\","))
                .when()
                .post("/api/v1/operations")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        Webhook persistedWebhook = webhookRepository.findById(UUID.fromString(webhookId))
                .orElseThrow(() -> new IllegalStateException("Webhook was not persisted"));

        Assertions.assertEquals("123456", persistedWebhook.getRemoteHookId());

        List<WebhookEvent> persistedEvents = webhookEventRepository
                .findByWebhookAndEventOrderByPriorityAsc(persistedWebhook, WebhookEventType.PUSH);

        Assertions.assertEquals(1, persistedEvents.size());
        Assertions.assertEquals("bang/*", persistedEvents.get(0).getPath());
        Assertions.assertEquals(WebhookEventPathType.PATTERN, persistedEvents.get(0).getPathType());

        wireMockServer.verify(1, postRequestedFor(urlEqualTo("/repos/acme/repo/hooks")));

        workspaceRepository.findById(UUID.fromString(workspaceIdCreated))
                .ifPresent(workspace -> {
                            Vcs vcs = workspace.getVcs();
                            workspace.setVcs(null);
                            workspaceRepository.save(workspace);
                            vcsRepository.delete(vcs);
                        }
                );
    }

    @Test
    void createWebhookFromAtomicOperationsWithoutPathTypeDefaultsToRegex() {
        workspaceIdCreated = createWorkspace();
        String workspaceId = workspaceIdCreated;
        stubGithubWebhookCreation();

        String webhookId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        webhookIdsCreated.add(UUID.fromString(webhookId));
        eventIdsCreated.add(UUID.fromString(eventId));

        given()
                .headers(
                        "Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", ATOMIC_CONTENT_TYPE,
                        "Accept", ATOMIC_CONTENT_TYPE
                )
                .body(buildRequestBody(workspaceId, webhookId, eventId, "^bang/.+", ""))
                .when()
                .post("/api/v1/operations")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());

        Webhook persistedWebhook = webhookRepository.findById(UUID.fromString(webhookId))
                .orElseThrow(() -> new IllegalStateException("Webhook was not persisted"));

        Assertions.assertEquals("123456", persistedWebhook.getRemoteHookId());

        List<WebhookEvent> persistedEvents = webhookEventRepository
                .findByWebhookAndEventOrderByPriorityAsc(persistedWebhook, WebhookEventType.PUSH);

        Assertions.assertEquals(1, persistedEvents.size());
        Assertions.assertEquals("^bang/.+", persistedEvents.get(0).getPath());
        Assertions.assertEquals(WebhookEventPathType.REGEX, persistedEvents.get(0).getPathType());

        wireMockServer.verify(1, postRequestedFor(urlEqualTo("/repos/acme/repo/hooks")));

        workspaceRepository.findById(UUID.fromString(workspaceIdCreated))
                .ifPresent(workspace -> {
                            Vcs vcs = workspace.getVcs();
                            workspace.setVcs(null);
                            workspaceRepository.save(workspace);
                            vcsRepository.delete(vcs);
                        }
                );
    }

    private void stubGithubWebhookCreation() {
        wireMockServer.stubFor(post(urlEqualTo("/repos/acme/repo/hooks"))
                .willReturn(aResponse()
                        .withStatus(HttpStatus.CREATED.value())
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"123456\"}")));
    }

    private String buildRequestBody(String workspaceId, String webhookId, String eventId, String path, String pathTypeField) {
        return """
                {
                  "atomic:operations": [
                    {
                      "op": "add",
                      "href": "/organization/%s/workspace/%s/webhook",
                      "data": {
                        "type": "webhook",
                        "id": "%s"
                      },
                      "relationships": {
                        "events": {
                          "data": [
                            {
                              "type": "webhook_event",
                              "id": "%s"
                            }
                          ]
                        }
                      }
                    },
                    {
                      "op": "add",
                      "href": "/organization/%s/workspace/%s/webhook/%s/events",
                      "data": {
                        "type": "webhook_event",
                        "id": "%s",
                        "attributes": {
                          "priority": 1,
                          "event": "PUSH",
                          "branch": "development",
                          "path": "%s",
                          %s
                          "templateId": "%s",
                          "prWorkflowEnabled": false
                        }
                      }
                    }
                  ]
                }
                """.formatted(
                ORGANIZATION_ID,
                workspaceId,
                webhookId,
                eventId,
                ORGANIZATION_ID,
                workspaceId,
                webhookId,
                eventId,
                path,
                pathTypeField,
                TEMPLATE_ID
        );
    }

    private String createWorkspace() {
        String workspaceId = given()
                .headers(
                        "Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json"
                )
                .body("""
                        {
                          "data": {
                            "type": "workspace",
                            "attributes": {
                              "name": "WebhookTestWorkspace-%s",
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
        vcs.setDescription("Webhook test VCS");
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setApiUrl("http://localhost:" + wireMockServer.port());
        vcs.setAccessToken("token-123");
        vcs.setOrganization(organization);
        vcs = vcsRepository.saveAndFlush(vcs);

        Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId))
                .orElseThrow(() -> new IllegalStateException("Workspace not found"));

        workspace.setVcs(vcs);
        workspaceRepository.saveAndFlush(workspace);

        workspaceIdsCreated.add(UUID.fromString(workspaceId));

        return workspaceId;
    }
}
