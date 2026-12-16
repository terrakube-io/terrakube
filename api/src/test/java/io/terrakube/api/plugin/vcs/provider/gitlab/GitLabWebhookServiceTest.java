package io.terrakube.api.plugin.vcs.provider.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import org.springframework.web.reactive.function.client.WebClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.terrakube.api.plugin.http.RawHttpTestServer;
import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.rs.job.JobStatus;

public class GitLabWebhookServiceTest {

    private GitLabWebhookService newService() {
        return new GitLabWebhookService(new ObjectMapper(), "https://localhost", "http://localhost",
                WebClient.builder(), 30, 25);
    }

    @Test
    public void parseGitLabPayloadParsesPushEvent() {
        String payload = "{\"object_kind\":\"push\",\"ref\":\"refs/heads/main\",\"checkout_sha\":\"abc123\","
                + "\"user_username\":\"jdoe\",\"commits\":[{\"added\":[\"main.tf\"],"
                + "\"modified\":[\"variables.tf\"],\"removed\":[]}]}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals("push", result.getEvent());
        assertEquals("main", result.getBranch());
        assertEquals("abc123", result.getCommit());
        assertTrue(result.isValid());
        assertTrue(result.getFileChanges().contains("main.tf"));
        assertTrue(result.getFileChanges().contains("variables.tf"));
    }

    @Test
    public void parseGitLabPayloadStoresMergeRequestIidForFileFetch() {
        String payload = "{\"object_kind\":\"merge_request\",\"object_attributes\":{\"iid\":42,"
                + "\"action\":\"open\",\"source_branch\":\"feature\",\"target_branch\":\"main\",\"last_commit\":{\"id\":\"def456\"}}}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals("merge_request", result.getEvent());
        assertEquals("feature", result.getBranch());
        assertEquals("main", result.getBaseBranch());
        assertEquals("def456", result.getCommit());
        assertEquals(42L, result.getPrNumber());
        // The MR iid is the marker used later to resolve the changed files per workspace
        assertEquals("42", result.getPrFilesUrl());
        assertTrue(result.isValid());
    }

    @Test
    public void parseGitLabPayloadIgnoresNoteWithoutMergeRequest() {
        String payload = """
                {
                  "object_kind": "note",
                  "object_attributes": {
                    "noteable_type": "Issue",
                    "note": "terrakube plan"
                  }
                }
                """;
        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());
        assertFalse(result.isValid());
    }

    @Test
    public void parseGitLabPayloadMarksInvalidWhenMergeRequestNoteLacksMergeRequestNodeOrIid() {
        String payloadMissingMr = """
                {
                  "object_kind": "note",
                  "object_attributes": {
                    "noteable_type": "MergeRequest",
                    "note": "terrakube plan",
                    "id": 123
                  },
                  "user": {"username": "jdoe"}
                }
                """;
        WebhookResult result1 = newService().parseGitLabPayload(payloadMissingMr, Map.of());
        assertFalse(result1.isValid());

        String payloadMissingIid = """
                {
                  "object_kind": "note",
                  "object_attributes": {
                    "noteable_type": "MergeRequest",
                    "note": "terrakube plan",
                    "id": 123
                  },
                  "user": {"username": "jdoe"},
                  "merge_request": {
                    "source_branch": "feature"
                  }
                }
                """;
        WebhookResult result2 = newService().parseGitLabPayload(payloadMissingIid, Map.of());
        assertFalse(result2.isValid());
    }

    @Test
    public void processWebhookMarksInvalidWhenMergeRequestNoteLacksMergeRequestNodeOrIid() {
        String token = "gitlab-test-token";
        Map<String, String> headers = Map.of("x-gitlab-token", token);
        io.terrakube.api.rs.workspace.Workspace workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setId(UUID.randomUUID());

        String payloadMissingMr = """
                {
                  "object_kind": "note",
                  "object_attributes": {
                    "noteable_type": "MergeRequest",
                    "note": "terrakube plan",
                    "id": 123
                  },
                  "user": {"username": "jdoe"}
                }
                """;
        WebhookResult result1 = newService().processWebhook(payloadMissingMr, headers, token, workspace);
        assertFalse(result1.isValid());

        String payloadMissingIid = """
                {
                  "object_kind": "note",
                  "object_attributes": {
                    "noteable_type": "MergeRequest",
                    "note": "terrakube plan",
                    "id": 123
                  },
                  "user": {"username": "jdoe"},
                  "merge_request": {
                    "source_branch": "feature"
                  }
                }
                """;
        WebhookResult result2 = newService().processWebhook(payloadMissingIid, headers, token, workspace);
        assertFalse(result2.isValid());
    }

    @Test
    public void parseGitLabPayloadParsesReleaseCreate() {
        String payload = "{\"object_kind\":\"release\",\"action\":\"create\",\"tag\":\"v1.0.0\","
                + "\"name\":\"Release 1.0.0\"}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals("release", result.getEvent());
        assertTrue(result.isRelease());
        assertTrue(result.isValid());
        assertEquals("Release 1.0.0", result.getBranch());
        assertEquals("v1.0.0", result.getTag());
    }

    @Test
    public void parseGitLabPayloadParsesTagPushForModulesOnly() {
        String payload = "{\"object_kind\":\"tag_push\",\"ref\":\"refs/tags/vpc/v1.4.0\",\"user_username\":\"jdoe\"}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals("tag_push", result.getEvent());
        assertEquals("vpc/v1.4.0", result.getTag());
        assertTrue(result.isValid());
        assertTrue(result.isModuleOnly());
        assertFalse(result.isRelease());
    }

    @Test
    public void parseGitLabPayloadBranchPushHasNoTag() {
        String payload = "{\"object_kind\":\"push\",\"ref\":\"refs/heads/main\",\"checkout_sha\":\"abc123\",\"commits\":[]}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals(null, result.getTag());
        assertFalse(result.isModuleOnly());
    }

    @Test
    public void parseGitLabPayloadMarksUnknownEventInvalid() {
        String payload = "{\"object_kind\":\"pipeline\"}";

        WebhookResult result = newService().parseGitLabPayload(payload, Map.of());

        assertEquals("pipeline", result.getEvent());
        assertFalse(result.isValid());
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnSuccess() {
        String description = GitLabWebhookService.buildCommitStatusDescription(JobStatus.completed,
                "Plan: 2 to add, 0 to change, 1 to destroy.");

        assertEquals("Your task has been completed successfully. Plan: 2 to add, 0 to change, 1 to destroy.",
                description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenNull() {
        String description = GitLabWebhookService.buildCommitStatusDescription(JobStatus.completed, null);

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenBlank() {
        String description = GitLabWebhookService.buildCommitStatusDescription(JobStatus.completed, "   ");

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnFailure() {
        String description = GitLabWebhookService.buildCommitStatusDescription(JobStatus.failed,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task has failed. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnError() {
        String description = GitLabWebhookService.buildCommitStatusDescription(JobStatus.unknown,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task ran into errors. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void repeatedCallsMustNotAccumulateHeadersOrFilters() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<java.util.List<String>> authHeaders = new java.util.ArrayList<>();
        java.util.List<java.util.List<String>> contentTypeHeaders = new java.util.ArrayList<>();

        server.createContext("/projects", exchange -> {
            java.util.List<String> auth = exchange.getRequestHeaders().get("Authorization");
            java.util.List<String> ct = exchange.getRequestHeaders().get("Content-Type");
            authHeaders.add(auth == null ? java.util.List.of() : java.util.List.copyOf(auth));
            contentTypeHeaders.add(ct == null ? java.util.List.of() : java.util.List.copyOf(ct));

            byte[] body = "{\"id\": 123}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            GitLabWebhookService service = newService();
            String serverUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            for (int i = 0; i < 5; i++) {
                String projectId = service.getGitlabProjectId("owner/repo", "token-" + i, serverUrl);
                assertEquals("123", projectId);
            }

            assertEquals(5, authHeaders.size());
            for (int i = 0; i < authHeaders.size(); i++) {
                java.util.List<String> auth = authHeaders.get(i);
                assertEquals(1, auth.size(), "request " + (i + 1) + " sent " + auth.size() + " Authorization headers: " + auth);
                assertEquals("Bearer token-" + i, auth.get(0));

                java.util.List<String> ct = contentTypeHeaders.get(i);
                assertEquals(1, ct.size(), "request " + (i + 1) + " sent " + ct.size() + " Content-Type headers: " + ct);
                assertEquals("application/json", ct.get(0));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void getGitlabProjectIdFailsWhenGitLabCannotBeReached() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        try {
            server.stubFor(get(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThrows(java.io.IOException.class,
                    () -> newService().getGitlabProjectId("owner/repo", "token", server.baseUrl()));
        } finally {
            server.stop();
        }
    }

    @Test
    public void getGitlabProjectIdReturnsEmptyWhenTheProjectIsNotListed() throws Exception {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        try {
            server.stubFor(get(urlPathEqualTo("/projects")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("[]")));

            assertEquals("", newService().getGitlabProjectId("owner/repo", "token", server.baseUrl()));
        } finally {
            server.stop();
        }
    }

    @org.junit.jupiter.api.Nested
    class CreateOrUpdateRepoWebhook {

        static final String HOOKS = "/projects/42/hooks";

        WireMockServer wireMockServer;
        GitLabWebhookService subject;
        RepoWebhook repoWebhook;

        @org.junit.jupiter.api.BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            subject = spy(newService());
            subject.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
            doReturn("42").when(subject).getGitlabProjectId(anyString(), anyString(), anyString());

            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            vcs.setAccessToken("token");
            repoWebhook = new RepoWebhook();
            repoWebhook.setId(UUID.randomUUID());
            repoWebhook.setRepositoryUrl("https://gitlab.com/group/repo");
            repoWebhook.setWebhookSecret("secret");
            repoWebhook.setVcs(vcs);
        }

        @org.junit.jupiter.api.AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        private String sync() {
            return subject.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), false, false);
        }

        @Test
        void failsWhenTheProjectCannotBeResolved() throws Exception {
            doThrow(new java.io.IOException("unreachable")).when(subject).getGitlabProjectId(anyString(), anyString(), anyString());
            repoWebhook.setRemoteHookId("111");

            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, this::sync);
            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void updatesTheStoredHookAndKeepsItsId() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(200)));

            assertEquals("111", sync());

            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void createsTheHookAgainWhenItWasDeletedOnGitLab() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            assertEquals("222", sync());

            wireMockServer.verify(1, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void raisesTheCreateErrorWhenTheProjectCannotBeReached() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS)).willReturn(aResponse().withStatus(404)));

            assertThrows(HttpClientErrorException.NotFound.class, this::sync);
        }

        @Test
        void doesNotCreateAnotherHookWhenTheUpdateIsRefusedForPermissions() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(403)));

            assertThrows(HttpClientErrorException.Forbidden.class, this::sync);

            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void tagEventsEnableTagPushEvents() throws Exception {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            subject.createOrUpdateRepoWebhook(repoWebhook, EnumSet.noneOf(WebhookEventType.class), false, true);

            var body = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst().getBodyAsString());
            assertTrue(body.path("tag_push_events").asBoolean());
            assertFalse(body.path("push_events").asBoolean());
        }

        @Test
        void tagPushEventsStayOffWithoutTagEvents() throws Exception {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            sync();

            var body = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst().getBodyAsString());
            assertFalse(body.path("tag_push_events").asBoolean());
            assertTrue(body.path("push_events").asBoolean());
        }

        @Test
        void registersSigningTokenWhenSecretUsesWhsecPrefixAndFlagEnabled() throws Exception {
            String signingToken = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
            repoWebhook.setWebhookSecret(signingToken);
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            sync();

            var body = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst().getBodyAsString());
            assertEquals(signingToken, body.path("signing_token").asText());
            assertTrue(body.path("token").isMissingNode());
        }

        @Test
        void registersLegacyTokenWhenSecretIsUuid() throws Exception {
            String uuidSecret = UUID.randomUUID().toString();
            repoWebhook.setWebhookSecret(uuidSecret);
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            sync();

            var body = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst().getBodyAsString());
            assertEquals(uuidSecret, body.path("token").asText());
            assertTrue(body.path("signing_token").isMissingNode());
        }

        @Test
        void fallsBackToLegacyTokenWhenSigningTokenDisabled() throws Exception {
            GitLabWebhookService legacyService = spy(new GitLabWebhookService(
                    new ObjectMapper(), "https://localhost", "http://localhost", WebClient.builder(), 30, 25, false));
            legacyService.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
            doReturn("42").when(legacyService).getGitlabProjectId(anyString(), anyString(), anyString());

            String signingToken = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
            repoWebhook.setWebhookSecret(signingToken);
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            legacyService.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), false, false);

            var body = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst().getBodyAsString());
            assertEquals(signingToken, body.path("token").asText());
            assertTrue(body.path("signing_token").isMissingNode());
        }
    }

    @org.junit.jupiter.api.Nested
    class MergeRequestApproval {

        static final String MR = "/projects/42/merge_requests/12";

        WireMockServer wireMockServer;
        GitLabWebhookService subject;
        io.terrakube.api.rs.workspace.Workspace workspace;

        @org.junit.jupiter.api.BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            subject = spy(newService());
            subject.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
            doReturn("42").when(subject).getGitlabProjectId(anyString(), anyString(), anyString());

            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            vcs.setAccessToken("token");
            workspace = new io.terrakube.api.rs.workspace.Workspace();
            workspace.setName("network");
            workspace.setSource("https://gitlab.com/group/repo");
            workspace.setVcs(vcs);
            stubNotes(approvalNote(1, AFTER_PUSH), approvalNote(7, AFTER_PUSH), approvalNote(8, AFTER_PUSH));
        }

        @org.junit.jupiter.api.AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        private void stubApprovals(String body) {
            wireMockServer.stubFor(get(urlEqualTo(MR + "/approvals")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(body)));
        }

        static final String PUSHED = "2026-12-06T10:00:00.000Z";
        static final String BEFORE_PUSH = "2026-12-06T09:00:00.000Z";
        static final String AFTER_PUSH = "2026-12-06T11:00:00.000Z";

        /** The head, and the merge request version GitLab created for it when it was pushed. */
        private void stubHead(String sha) {
            wireMockServer.stubFor(get(urlEqualTo(MR)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("{\"iid\":12,\"sha\":\"" + sha + "\",\"state\":\"opened\",\"author\":{\"id\":7}}")));
            wireMockServer.stubFor(get(urlEqualTo(MR + "/versions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("[{\"head_commit_sha\":\"" + sha + "\",\"created_at\":\"" + PUSHED + "\"},"
                            + "{\"head_commit_sha\":\"older\",\"created_at\":\"2026-12-05T10:00:00.000Z\"}]")));
        }

        private static String approvalNote(int userId, String at) {
            return "{\"system\":true,\"body\":\"approved this merge request\",\"author\":{\"id\":" + userId
                    + "},\"created_at\":\"" + at + "\"}";
        }

        private void stubNotes(String... notes) {
            wireMockServer.stubFor(get(urlPathEqualTo(MR + "/notes")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("[" + String.join(",", notes) + "]")));
        }

        @Test
        void approvedWithNoApprovalsLeftIsApproved() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertTrue(approval.get().approved());
            assertEquals("abc123", approval.get().headSha());
            assertTrue(approval.get().open());
        }

        @Test
        void approvalsLeftIsNotApproved() {
            stubApprovals("{\"approved\":false,\"approvals_left\":1,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("1 approval(s) left", approval.get().decision());
        }

        @Test
        void noApprovalIsNotApprovedEvenWhenNoRuleRequiresOne() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[]}");
            stubHead("abc123");

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("no approvals", approval.get().decision());
        }

        @Test
        void theAuthorsOwnApprovalDoesNotCount() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":7}}]}");
            stubHead("abc123");

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("only approved by its author", approval.get().decision());
        }

        @Test
        void anotherApprovalCountsNextToTheAuthors() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,"
                    + "\"approved_by\":[{\"user\":{\"id\":7}},{\"user\":{\"id\":8}}]}");
            stubHead("abc123");

            assertTrue(subject.getMergeRequestApproval(workspace, 12).get().approved());
        }

        @Test
        void anApproverWithoutAUserIdDoesNotCount() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,"
                    + "\"approved_by\":[{\"user\":{\"id\":7}},{\"user\":{\"username\":\"ghost\"}}]}");
            stubHead("abc123");

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
        }

        @Test
        void isEmptyWhenTheMergeRequestHasNoAuthor() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            wireMockServer.stubFor(get(urlEqualTo(MR)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("{\"iid\":12,\"sha\":\"abc123\"}")));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }

        @Test
        void isEmptyWithoutCallingGitLabWhenTheUrlLeavesTheApiPath() throws Exception {
            doReturn("../../evil").when(subject).getGitlabProjectId(anyString(), anyString(), anyString());

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
            wireMockServer.verify(0, getRequestedFor(urlPathMatching(".*")));
        }

        @Test
        void anApprovalOfAnEarlierPushDoesNotCount() {
            // Without "Reset approvals on push" (GitLab Premium) the approval is still listed after the push.
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            stubNotes(approvalNote(1, BEFORE_PUSH));

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("approved before the latest push", approval.get().decision());
            assertTrue(approval.get().approvedBeforeLatestPush());
        }

        @Test
        void freshApprovalsMustMeetTheRequiredCount() {
            // C (1) and D (8) approved commit 1; after the push only D approved again. GitLab still counts C.
            stubApprovals("{\"approved\":true,\"approvals_required\":2,\"approvals_left\":0,"
                    + "\"approved_by\":[{\"user\":{\"id\":1}},{\"user\":{\"id\":8}}]}");
            stubHead("abc123");
            stubNotes(approvalNote(8, AFTER_PUSH), approvalNote(1, BEFORE_PUSH), approvalNote(8, BEFORE_PUSH));

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("only 1 of 2 approvals given after the latest push", approval.get().decision());
            assertTrue(approval.get().approvedBeforeLatestPush());
        }

        @Test
        void freshApprovalsThatMeetTheRequiredCountAreApproved() {
            stubApprovals("{\"approved\":true,\"approvals_required\":2,\"approvals_left\":0,"
                    + "\"approved_by\":[{\"user\":{\"id\":1}},{\"user\":{\"id\":8}}]}");
            stubHead("abc123");

            assertTrue(subject.getMergeRequestApproval(workspace, 12).get().approved());
        }

        @Test
        void anApprovalGivenAgainAfterThePushCounts() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            stubNotes(approvalNote(1, AFTER_PUSH), approvalNote(1, BEFORE_PUSH));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).get().approved());
        }

        @Test
        void aUserNoteThatQuotesTheApprovalTextDoesNotCount() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            stubNotes("{\"system\":false,\"body\":\"approved this merge request\",\"author\":{\"id\":1},"
                    + "\"created_at\":\"" + AFTER_PUSH + "\"}");

            assertFalse(subject.getMergeRequestApproval(workspace, 12).get().approved());
        }

        @Test
        void isEmptyWhenTheHeadIsNotAMergeRequestVersion() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            wireMockServer.stubFor(get(urlEqualTo(MR + "/versions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("[]")));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }

        @Test
        void anApproverWithoutAnApprovalNoteDoesNotCount() {
            // Listed in approved_by, but its approval note is not among the newest notes, or missing.
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            stubNotes(approvalNote(8, AFTER_PUSH));

            var approval = subject.getMergeRequestApproval(workspace, 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("approved before the latest push", approval.get().decision());
        }

        @Test
        void isEmptyWhenTheVersionsCannotBeRead() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            wireMockServer.stubFor(get(urlEqualTo(MR + "/versions")).willReturn(aResponse().withStatus(500)));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }

        @Test
        void theNewestVersionOfTheHeadCountsAfterAForcePushBackToIt() {
            // abc123 was pushed at 08:00, force-pushed away, then pushed back at PUSHED (10:00). An approval at 09:00
            // was given before the head came back, so it does not count.
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            wireMockServer.stubFor(get(urlEqualTo(MR + "/versions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("[{\"head_commit_sha\":\"abc123\",\"created_at\":\"" + PUSHED + "\"},"
                            + "{\"head_commit_sha\":\"other\",\"created_at\":\"2026-12-06T08:30:00.000Z\"},"
                            + "{\"head_commit_sha\":\"abc123\",\"created_at\":\"2026-12-06T08:00:00.000Z\"}]")));
            stubNotes(approvalNote(1, BEFORE_PUSH));

            assertFalse(subject.getMergeRequestApproval(workspace, 12).get().approved());
        }

        @Test
        void isEmptyWhenTheNotesCannotBeRead() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            stubHead("abc123");
            wireMockServer.stubFor(get(urlPathEqualTo(MR + "/notes")).willReturn(aResponse().withStatus(500)));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }

        @Test
        void isEmptyWhenTheApprovalsCannotBeRead() {
            wireMockServer.stubFor(get(urlEqualTo(MR + "/approvals")).willReturn(aResponse().withStatus(403)));
            stubHead("abc123");

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }

        @Test
        void isEmptyWhenTheHeadCannotBeRead() {
            stubApprovals("{\"approved\":true,\"approvals_left\":0,\"approved_by\":[{\"user\":{\"id\":1}}]}");
            wireMockServer.stubFor(get(urlEqualTo(MR)).willReturn(aResponse().withStatus(500)));

            assertTrue(subject.getMergeRequestApproval(workspace, 12).isEmpty());
        }
    }

    @org.junit.jupiter.api.Nested
    class DeleteWebhookContract {

        @Test
        void returnsTrueOn2xxAnd404AndFalseWhenProjectLookupFails() throws Exception {
            WireMockServer server = new WireMockServer(options().dynamicPort());
            server.start();
            try {
                GitLabWebhookService localSubject = newService();
                localSubject.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
                Vcs vcs = new Vcs();
                vcs.setApiUrl(server.baseUrl() + "/api/v4");
                vcs.setAccessToken("gl-token");
                io.terrakube.api.rs.workspace.Workspace workspace = new io.terrakube.api.rs.workspace.Workspace();
                workspace.setSource(server.baseUrl() + "/owner/repo");
                workspace.setVcs(vcs);

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo("/api/v4/projects"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse()
                                .withStatus(200)
                                .withHeader("Content-Type", "application/json")
                                .withBody("[{\"id\":42,\"path_with_namespace\":\"owner/repo\"}]")));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/api/v4/projects/42/hooks/7"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(204)));
                assertTrue(localSubject.deleteWebhook(workspace, "7"));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/api/v4/projects/42/hooks/404"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(404)));
                assertTrue(localSubject.deleteWebhook(workspace, "404"));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo("/api/v4/projects"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse()
                                .withStatus(200)
                                .withHeader("Content-Type", "application/json")
                                .withBody("[]")));
                assertFalse(localSubject.deleteWebhook(workspace, "7"));
            } finally {
                server.stop();
            }
        }
    }

    @org.junit.jupiter.api.Nested
    class CreateOrUpdateWebhook {

        static final String HOOKS = "/projects/42/hooks";

        WireMockServer wireMockServer;
        GitLabWebhookService subject;
        Workspace workspace;
        Webhook webhook;

        @org.junit.jupiter.api.BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            subject = spy(newService());
            doReturn("42").when(subject).getGitlabProjectId(anyString(), anyString(), anyString());

            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            vcs.setAccessToken("token");
            Organization organization = new Organization();
            organization.setName("org");
            workspace = new Workspace();
            workspace.setId(UUID.randomUUID());
            workspace.setName("ws");
            workspace.setSource("https://gitlab.com/group/repo");
            workspace.setVcs(vcs);
            workspace.setOrganization(organization);
            webhook = new Webhook();
            webhook.setId(UUID.randomUUID());
        }

        @org.junit.jupiter.api.AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        @Test
        void createsTheHookWithTheSameRequestAndReturnsItsId() {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS)).willReturn(aResponse().withStatus(201)
                    .withHeader("Content-Type", "application/json").withBody("{\"id\":777}")));

            assertEquals("777", subject.createOrUpdateWebhook(workspace, webhook));

            String secret = Base64.getEncoder()
                    .encodeToString(workspace.getId().toString().getBytes(StandardCharsets.UTF_8));
            String expectedBody = "{\"url\":\"https://localhost/webhook/v1/" + webhook.getId()
                    + "\",\"push_events\":\"true\", \"merge_requests_events\": \"true\", \"releases_events\": true"
                    + ", \"enable_ssl_verification\":\"false\",\"token\":\"" + secret + "\"}";
            wireMockServer.verify(postRequestedFor(urlEqualTo(HOOKS))
                    .withHeader("Authorization", equalTo("Bearer token"))
                    .withHeader("Accept", equalTo("application/json"))
                    .withHeader("Content-Type", equalTo("application/json"))
                    .withRequestBody(equalTo(expectedBody)));
        }

        @Test
        void updatesAnExistingHookWithPut() {
            webhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(200)));

            assertEquals("111", subject.createOrUpdateWebhook(workspace, webhook));

            wireMockServer.verify(putRequestedFor(urlEqualTo(HOOKS + "/111"))
                    .withHeader("Authorization", equalTo("Bearer token")));
        }

        @Test
        void aStalledCreateIsReportedAsAnIoError() throws Exception {
            // HttpURLConnection reads a POST's status lazily; the timeout must still surface as the
            // ResourceAccessException ("I/O error on POST request ...") RestTemplate raised.
            GitLabWebhookService shortTimeout = spy(new GitLabWebhookService(new ObjectMapper(), "https://localhost",
                    "http://localhost", WebClient.builder(), 1, 25));
            doReturn("42").when(shortTimeout).getGitlabProjectId(anyString(), anyString(), anyString());
            try (RawHttpTestServer stalled = RawHttpTestServer.start(RawHttpTestServer.Response.NONE)) {
                workspace.getVcs().setApiUrl(stalled.url(""));

                ResourceAccessException e = assertThrows(ResourceAccessException.class,
                        () -> shortTimeout.createOrUpdateWebhook(workspace, webhook));

                assertTrue(e.getMessage().startsWith("I/O error on POST request"), e.getMessage());
            }
        }

        @Test
        void aRedirectOnCreateIsNotFollowedAndFailsTheCall() {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(302).withHeader("Location", "/elsewhere")));

            ResourceAccessException e = assertThrows(ResourceAccessException.class,
                    () -> subject.createOrUpdateWebhook(workspace, webhook));

            assertEquals("GitLab answered POST with redirect status 302; the hook was not saved", e.getMessage());
            wireMockServer.verify(0, anyRequestedFor(urlEqualTo("/elsewhere")));
        }

        @Test
        void aRedirectOnUpdateIsNotFollowedAndFailsTheCall() {
            webhook.setRemoteHookId("111");
            wireMockServer.stubFor(put(urlEqualTo(HOOKS + "/111"))
                    .willReturn(aResponse().withStatus(301).withHeader("Location", "/elsewhere")));

            ResourceAccessException e = assertThrows(ResourceAccessException.class,
                    () -> subject.createOrUpdateWebhook(workspace, webhook));

            assertEquals("GitLab answered PUT with redirect status 301; the hook was not saved", e.getMessage());
            wireMockServer.verify(0, anyRequestedFor(urlEqualTo("/elsewhere")));
        }
    }

    @org.junit.jupiter.api.Nested
    class SendCommitStatus {

        static final String STATUSES = "/projects/42/statuses/abc123";
        static final String PROJECTS = "[{\"id\":42,\"path_with_namespace\":\"owner/repo\"}]";

        WireMockServer server;
        Job job;

        @org.junit.jupiter.api.BeforeEach
        void setUp() {
            server = new WireMockServer(options().dynamicPort());
            server.start();

            Vcs vcs = new Vcs();
            vcs.setApiUrl(server.baseUrl());
            vcs.setAccessToken("token");
            Organization organization = new Organization();
            organization.setId(UUID.randomUUID());
            Workspace workspace = new Workspace();
            workspace.setId(UUID.randomUUID());
            workspace.setOrganization(organization);
            workspace.setSource("https://gitlab.example.com/owner/repo.git");
            workspace.setVcs(vcs);
            job = new Job();
            job.setId(100);
            job.setCommitId("abc123");
            job.setWorkspace(workspace);
        }

        @org.junit.jupiter.api.AfterEach
        void tearDown() {
            server.stop();
        }

        private void send() {
            newService().sendCommitStatus(job, "Terrakube - org - workspace", GitlabCommitStatus.success, "Apply finished");
        }

        @Test
        void retriesTheStatusAfterTheConnectionIsReset() {
            server.stubFor(get(urlPathEqualTo("/projects")).willReturn(okJson(PROJECTS)));
            server.stubFor(post(urlEqualTo(STATUSES)).inScenario("reset").whenScenarioStateIs(STARTED)
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("recovered"));
            server.stubFor(post(urlEqualTo(STATUSES)).inScenario("reset").whenScenarioStateIs("recovered")
                    .willReturn(aResponse().withStatus(201)));

            send();

            server.verify(2, postRequestedFor(urlEqualTo(STATUSES)));
        }

        @Test
        void retriesWhenTheProjectLookupIsReset() {
            server.stubFor(get(urlPathEqualTo("/projects")).inScenario("lookup").whenScenarioStateIs(STARTED)
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("recovered"));
            server.stubFor(get(urlPathEqualTo("/projects")).inScenario("lookup").whenScenarioStateIs("recovered")
                    .willReturn(okJson(PROJECTS)));
            server.stubFor(post(urlEqualTo(STATUSES)).willReturn(aResponse().withStatus(201)));

            send();

            server.verify(1, postRequestedFor(urlEqualTo(STATUSES)));
        }

        @Test
        void doesNotRetryWhenGitLabRejectsTheStatus() {
            server.stubFor(get(urlPathEqualTo("/projects")).willReturn(okJson(PROJECTS)));
            server.stubFor(post(urlEqualTo(STATUSES)).willReturn(aResponse().withStatus(400)));

            send();

            server.verify(1, postRequestedFor(urlEqualTo(STATUSES)));
        }

        @Test
        void givesUpAfterThreeAttempts() {
            server.stubFor(get(urlPathEqualTo("/projects")).willReturn(okJson(PROJECTS)));
            server.stubFor(post(urlEqualTo(STATUSES)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            send();

            server.verify(3, postRequestedFor(urlEqualTo(STATUSES)));
        }
    }
}
