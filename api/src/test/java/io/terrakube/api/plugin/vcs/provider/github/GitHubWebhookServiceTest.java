package io.terrakube.api.plugin.vcs.provider.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;

import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

public class GitHubWebhookServiceTest {

    private final GitHubWebhookService subject = new GitHubWebhookService(new ObjectMapper(), null);

    @Nested
    class WebhookRunAuthor {

        @ParameterizedTest
        @MethodSource("pushAuthors")
        void pushUsesSenderLoginWithPusherNameFallback(String sender, String pusher, String expectedAuthor)
                throws Exception {
            String senderField = sender == null ? "" : "\"sender\": " + sender + ",";
            String payload = """
                    {
                      "ref": "refs/heads/main",
                      "pusher": %s,
                      %s
                      "head_commit": {"id": "abc123"},
                      "commits": []
                    }
                    """.formatted(pusher, senderField);

            WebhookResult result = processWebhook("push", payload);

            assertTrue(result.isValid());
            assertEquals(expectedAuthor, result.getCreatedBy());
        }

        @Test
        void pullRequestKeepsAuthorLoginWhenSenderDiffers() throws Exception {
            String payload = """
                    {
                      "action": "synchronize",
                      "number": 42,
                      "repository": {"owner": {"login": "owner"}, "name": "repo"},
                      "sender": {"login": "another-user"},
                      "pull_request": {
                        "user": {"login": "octocat"},
                        "head": {"sha": "abc123", "ref": "feature"},
                        "base": {"ref": "main"},
                        "url": "https://api.github.com/repos/owner/repo/pulls/42"
                      }
                    }
                    """;

            WebhookResult result = processWebhook("pull_request", payload);

            assertTrue(result.isValid());
            assertEquals("octocat", result.getCreatedBy());
            assertEquals("feature", result.getBranch());
            assertEquals("main", result.getBaseBranch());
        }

        private static Stream<Arguments> pushAuthors() {
            String sender = "{\"login\":\"octocat\"}";
            String pusher = "{\"name\":\"pusher-user\",\"email\":\"pusher@example.com\"}";
            return Stream.of(
                    Arguments.of(sender, pusher, "octocat"),
                    Arguments.of(sender, "{\"name\":\"pusher-user\",\"email\":null}", "octocat"),
                    Arguments.of(sender, "{\"name\":\"pusher-user\"}", "octocat"),
                    Arguments.of(null, pusher, "pusher-user"),
                    Arguments.of("null", pusher, "pusher-user"),
                    Arguments.of("{}", pusher, "pusher-user"),
                    Arguments.of("{\"login\":null}", pusher, "pusher-user"),
                    Arguments.of("{\"login\":\"\"}", pusher, "pusher-user"),
                    Arguments.of("{\"login\":\"   \"}", pusher, "pusher-user"),
                    Arguments.of("{\"login\":\"github-actions[bot]\"}", pusher, "github-actions[bot]"));
        }

        private WebhookResult processWebhook(String event, String payload) throws Exception {
            String token = Base64.getEncoder().encodeToString("workspace-id".getBytes(StandardCharsets.UTF_8));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));

            return subject.processWebhook(payload, Map.of(
                    "x-github-event", event,
                    "x-hub-signature-256", signature), token, null, null);
        }
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnSuccess() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.completed,
                "Plan: 2 to add, 0 to change, 1 to destroy.");

        assertEquals("Your task has been completed successfully. Plan: 2 to add, 0 to change, 1 to destroy.",
                description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenNull() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.completed, null);

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenBlank() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.completed, "   ");

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnFailure() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.failed,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task has failed. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnError() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.unknown,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task ran into errors. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void buildCommitStatusDescriptionDefaultsToQueueMessage() {
        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.queue, null);

        assertEquals("Your task is in Terrakube queue.", description);
    }

    @Test
    public void buildCommitStatusDescriptionTruncatesAt140Characters() {
        String longSummary = "Plan: " + "1".repeat(200) + " to add, 0 to change, 0 to destroy.";

        String description = GitHubWebhookService.buildCommitStatusDescription(JobStatus.completed, longSummary);

        assertEquals(140, description.length());
        assertTrue(description.startsWith("Your task has been completed successfully. Plan:"));
    }

    @Nested
    class ParseChangedFilesFromPage {

        @Test
        void collectsFilenamesFromEveryEntry() throws Exception {
            String body = "["
                    + "{\"filename\":\"modules/network/main.tf\"},"
                    + "{\"filename\":\"modules/database/main.tf\"}"
                    + "]";

            List<String> files = subject.parseChangedFilesFromPage(body);

            assertThat(files).containsExactly("modules/network/main.tf", "modules/database/main.tf");
        }

        @Test
        void includesPreviousFilenameForRenamedEntries() throws Exception {
            String body = "[{\"filename\":\"modules/network-v2/main.tf\","
                    + "\"status\":\"renamed\",\"previous_filename\":\"modules/network/main.tf\"}]";

            List<String> files = subject.parseChangedFilesFromPage(body);

            assertThat(files).containsExactlyInAnyOrder("modules/network-v2/main.tf", "modules/network/main.tf");
        }

        @Test
        void doesNotAddAPreviousFilenameEntryWhenAbsent() throws Exception {
            String body = "[{\"filename\":\"modules/network/main.tf\"}]";

            List<String> files = subject.parseChangedFilesFromPage(body);

            assertThat(files).containsExactly("modules/network/main.tf");
        }
    }

    @Nested
    class WithPerPage {

        @Test
        void appendsAsFirstQueryParamWhenUrlHasNone() {
            String url = subject.withPerPage("https://api.github.com/repos/owner/repo/pulls/42/files");

            assertThat(url).isEqualTo("https://api.github.com/repos/owner/repo/pulls/42/files?per_page=100");
        }

        @Test
        void appendsAsAdditionalQueryParamWhenUrlAlreadyHasOne() {
            String url = subject.withPerPage("https://api.github.com/repos/owner/repo/pulls/42/files?page=2");

            assertThat(url).isEqualTo("https://api.github.com/repos/owner/repo/pulls/42/files?page=2&per_page=100");
        }
    }

    @Nested
    class ExtractNextPageUrl {

        @Test
        void returnsTheRelNextUrlWhenPresentAmongMultipleLinks() {
            String linkHeader = "<https://api.github.com/repos/owner/repo/pulls/42/files?page=2>; rel=\"next\", "
                    + "<https://api.github.com/repos/owner/repo/pulls/42/files?page=5>; rel=\"last\"";

            String next = subject.extractNextPageUrl(linkHeader);

            assertThat(next).isEqualTo("https://api.github.com/repos/owner/repo/pulls/42/files?page=2");
        }

        @Test
        void returnsNullWhenOnlyRelLastIsPresent() {
            String linkHeader = "<https://api.github.com/repos/owner/repo/pulls/42/files?page=1>; rel=\"first\", "
                    + "<https://api.github.com/repos/owner/repo/pulls/42/files?page=1>; rel=\"prev\"";

            assertNull(subject.extractNextPageUrl(linkHeader));
        }

        @Test
        void returnsNullForMissingHeader() {
            assertNull(subject.extractNextPageUrl(null));
        }

        @Test
        void returnsNullForBlankHeader() {
            assertNull(subject.extractNextPageUrl("   "));
        }
    }

    @Nested
    class PrCommentJson {

        WireMockServer wireMockServer;
        GitHubWebhookService subjectWithRestClient;
        Job job;

        @BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            TokenService tokenService = mock(TokenService.class);
            when(tokenService.getAccessToken(any(String[].class), any())).thenReturn("test-token");
            subjectWithRestClient = new GitHubWebhookService(new ObjectMapper(), tokenService);
            subjectWithRestClient.setWebhookRestClient(
                    RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());

            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            Workspace workspace = new Workspace();
            workspace.setSource("https://github.com/owner/repo");
            workspace.setVcs(vcs);
            workspace.setName("test-ws");
            job = new Job();
            job.setWorkspace(workspace);
            job.setPrNumber(42);
        }

        @AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        @ParameterizedTest
        @MethodSource("commentBodies")
        void createsCommentWithValidUtf8Json(String markdown) throws Exception {
            wireMockServer.stubFor(post(urlPathMatching("/repos/owner/repo/issues/42/comments"))
                    .willReturn(aResponse().withStatus(201)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":12345}")));

            assertEquals("12345", subjectWithRestClient.postPrComment(job, markdown));

            assertCommentBody(markdown);
        }

        @ParameterizedTest
        @MethodSource("commentBodies")
        void updatesCommentWithValidUtf8Json(String markdown) throws Exception {
            wireMockServer.stubFor(patch(urlPathMatching("/repos/owner/repo/issues/comments/12345"))
                    .willReturn(aResponse().withStatus(200)));

            assertTrue(subjectWithRestClient.updatePrComment(job, "12345", markdown));

            assertCommentBody(markdown);
        }

        @Test
        void doesNotAddContentTypeWhenResolvingPrDetails() {
            String path = "/repos/owner/repo/pulls/42";
            wireMockServer.stubFor(get(urlPathMatching(path))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json")
                            .withBody("{\"head\":{\"sha\":\"abc123\",\"ref\":\"feature\"},\"base\":{\"ref\":\"main\"}}")));
            Workspace workspace = job.getWorkspace();

            WebhookResult result = new WebhookResult();
            assertTrue(subjectWithRestClient.resolvePrDetails(workspace.getVcs(), workspace.getSource(),
                    workspace.getVcs().getApiUrl() + path, result));
            assertEquals("feature", result.getBranch());
            assertEquals("main", result.getBaseBranch());

            assertNull(wireMockServer.getAllServeEvents().getFirst().getRequest()
                    .getHeader(HttpHeaders.CONTENT_TYPE));
        }

        @Test
        void doesNotAddJsonContentTypeWhenFetchingPrFiles() {
            String path = "/repos/owner/repo/pulls/42/files";
            wireMockServer.stubFor(get(urlPathMatching(path))
                    .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("[]")));
            Workspace workspace = job.getWorkspace();

            assertTrue(subjectWithRestClient.fetchPrFileChanges(workspace.getVcs(), workspace.getSource(),
                    workspace.getVcs().getApiUrl() + path).isEmpty());

            String contentType = wireMockServer.getAllServeEvents().getFirst().getRequest()
                    .getHeader(HttpHeaders.CONTENT_TYPE);
            assertTrue(contentType == null || !MediaType.APPLICATION_JSON.isCompatibleWith(
                    MediaType.parseMediaType(contentType)));
        }

        private static Stream<String> commentBodies() {
            StringBuilder markdown = new StringBuilder(
                    "\u001b[32m+ resource\u001b[0m\nPlan: 1 to add, 0 to change, 0 to destroy.\n\"quoted\" \\ path\n");
            for (char control = 0; control < 0x20; control++) {
                markdown.append(control);
            }
            return Stream.of(markdown.toString(),
                    "✅ Plan: 1 to add. 🟢 create 🔵 update ⚪ unknown", "café 中文 日本語 🚀");
        }

        private void assertCommentBody(String markdown) throws Exception {
            assertEquals(1, wireMockServer.getAllServeEvents().size());
            var request = wireMockServer.getAllServeEvents().getFirst().getRequest();
            assertEquals(markdown, new ObjectMapper().readTree(request.getBody()).path("body").asText());
            assertTrue(MediaType.APPLICATION_JSON.isCompatibleWith(
                    MediaType.parseMediaType(request.getHeader(HttpHeaders.CONTENT_TYPE))));
        }
    }

    @Nested
    class SendCommitStatus {

        WireMockServer wireMockServer;
        TokenService tokenService;
        GitHubWebhookService subjectWithRestClient;

        @BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            tokenService = mock(TokenService.class);
            when(tokenService.getAccessToken(any(String[].class), any())).thenReturn("test-token");
            subjectWithRestClient = new GitHubWebhookService(new ObjectMapper(), tokenService);
            subjectWithRestClient.setWebhookRestClient(RestClientFactory.builder(new SimpleClientHttpRequestFactory()).build());

            wireMockServer.stubFor(post(urlPathMatching("/repos/owner/repo/statuses/.*"))
                    .willReturn(aResponse().withStatus(201)));
        }

        @AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        @Test
        void neverCallsThePullsStatusesEndpoint() {
            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            Organization organization = new Organization();
            organization.setName("test-org");
            Workspace workspace = new Workspace();
            workspace.setSource("https://github.com/owner/repo");
            workspace.setVcs(vcs);
            workspace.setOrganization(organization);
            workspace.setName("test-ws");
            Job job = new Job();
            job.setWorkspace(workspace);
            job.setCommitId("abc123");
            job.setStatus(JobStatus.completed);

            subjectWithRestClient.sendCommitStatus(job, JobStatus.completed, null);

            wireMockServer.verify(1, postRequestedFor(urlPathMatching("/repos/owner/repo/statuses/.*")));
            wireMockServer.verify(0, postRequestedFor(urlPathMatching(".*/pulls/.*/statuses.*")));
        }
    }

    @Nested
    class CreateOrUpdateRepoWebhook {

        static final String HOOKS = "/repos/owner/repo/hooks";

        WireMockServer wireMockServer;
        GitHubWebhookService subjectWithRestClient;
        RepoWebhook repoWebhook;

        @BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            wireMockServer.stubFor(get(urlEqualTo(HOOKS + "/111"))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody("{\"config\":{\"url\":\"https://private.example.com/old\","
                                    + "\"content_type\":\"json\",\"insecure_ssl\":\"0\",\"secret\":\"********\"}}")));
            TokenService tokenService = mock(TokenService.class);
            when(tokenService.getAccessToken(any(String[].class), any())).thenReturn("test-token");
            subjectWithRestClient = new GitHubWebhookService(new ObjectMapper(), tokenService);
            ReflectionTestUtils.setField(subjectWithRestClient, "apiBaseUrl", "https://private.example.com");
            ReflectionTestUtils.setField(subjectWithRestClient, "insecureSsl", "0");
            subjectWithRestClient.setWebhookRestClient(
                    RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());

            Vcs vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
            repoWebhook = new RepoWebhook();
            repoWebhook.setId(UUID.randomUUID());
            repoWebhook.setRepositoryUrl("https://github.com/owner/repo");
            repoWebhook.setWebhookSecret("secret");
            repoWebhook.setVcs(vcs);
        }

        @AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        private String sync() {
            return subjectWithRestClient.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), false, false);
        }

        @Test
        void failsInsteadOfKeepingTheStoredIdWhenNoTokenCanBeObtained() throws Exception {
            TokenService failing = mock(TokenService.class);
            when(failing.getAccessToken(any(String[].class), any()))
                    .thenThrow(new io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException("no token", null, false));
            GitHubWebhookService noToken = new GitHubWebhookService(new ObjectMapper(), failing);
            noToken.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
            repoWebhook.setRemoteHookId("111");

            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> noToken.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), false, false));
            repoWebhook.setRemoteHookId(null);
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> noToken.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), false, false));
        }

        @Test
        void doesNotKeepTheDeletedIdWhenTheNewHookHasNoId() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json").withBody("{}")));

            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, this::sync);
        }

        @Test
        void updatesTheStoredHookAndKeepsItsId() throws Exception {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(200)));

            assertEquals("111", sync());

            wireMockServer.verify(1, patchRequestedFor(urlEqualTo(HOOKS + "/111")));
            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
            var request = wireMockServer.findAll(patchRequestedFor(urlEqualTo(HOOKS + "/111"))).getFirst();
            assertFalse(new ObjectMapper().readTree(request.getBodyAsString()).has("config"));
        }

        @Test
        void explicitOverrideReconcilesChangedUrlThenLeavesMatchingConfigUntouched() throws Exception {
            ReflectionTestUtils.setField(subjectWithRestClient, "insecureSsl", "1");
            ReflectionTestUtils.setField(subjectWithRestClient, "apiBaseUrl", "https://hooks.example.com");
            ReflectionTestUtils.setField(subjectWithRestClient, "reconcileWebhookUrl", true);
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(200)));
            String expectedUrl = "https://hooks.example.com/webhook/v2/" + repoWebhook.getId();

            assertEquals("111", sync());

            var requests = wireMockServer.findAll(patchRequestedFor(urlEqualTo(HOOKS + "/111")));
            assertEquals(1, requests.size());
            var body = new ObjectMapper().readTree(requests.getFirst().getBodyAsString());
            assertEquals(expectedUrl, body.path("config").path("url").asText());
            assertEquals("secret", body.path("config").path("secret").asText());
            assertEquals("json", body.path("config").path("content_type").asText());
            assertEquals("0", body.path("config").path("insecure_ssl").asText());
            assertTrue(body.path("active").asBoolean());
            assertEquals("push", body.path("events").get(0).asText());

            // GitHub now returns the configuration written by the first sync.
            var current = new ObjectMapper().createObjectNode();
            current.set("config", body.path("config").deepCopy());
            current.withObject("config").put("secret", "********");
            wireMockServer.stubFor(get(urlEqualTo(HOOKS + "/111"))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody(current.toString())));
            wireMockServer.resetRequests();

            // Event changes must still be sent without rewriting the matching config.
            assertEquals("111", subjectWithRestClient.createOrUpdateRepoWebhook(repoWebhook,
                    EnumSet.of(WebhookEventType.PUSH), true, false));

            requests = wireMockServer.findAll(patchRequestedFor(urlEqualTo(HOOKS + "/111")));
            assertEquals(1, requests.size());
            body = new ObjectMapper().readTree(requests.getFirst().getBodyAsString());
            assertFalse(body.has("config"));
            assertTrue(body.path("active").asBoolean());
            assertEquals("[\"push\",\"issue_comment\"]", body.path("events").toString());
            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void overrideDoesNotWriteWhenRemoteDeliverySettingsCannotBeRead() {
            ReflectionTestUtils.setField(subjectWithRestClient, "reconcileWebhookUrl", true);
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(get(urlEqualTo(HOOKS + "/111"))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody("{\"config\":{}}")));

            assertThrows(IllegalStateException.class, this::sync);
            wireMockServer.verify(0, patchRequestedFor(urlEqualTo(HOOKS + "/111")));
            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void overrideCreatesAndRecreatesHooksWithSameSecret(boolean recreate) throws Exception {
            ReflectionTestUtils.setField(subjectWithRestClient, "apiBaseUrl", "https://hooks.example.com");
            ReflectionTestUtils.setField(subjectWithRestClient, "reconcileWebhookUrl", true);
            if (recreate) {
                repoWebhook.setRemoteHookId("111");
                wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            }
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":333}")));

            assertEquals("333", sync());

            var request = wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst();
            var config = new ObjectMapper().readTree(request.getBodyAsString()).path("config");
            assertEquals("https://hooks.example.com/webhook/v2/" + repoWebhook.getId(), config.path("url").asText());
            assertEquals("secret", config.path("secret").asText());
            assertEquals("0", config.path("insecure_ssl").asText());
            assertEquals("json", config.path("content_type").asText());
        }

        @Test
        void createsTheHookAgainWhenItWasDeletedOnGitHub() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111"))
                    .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                            .withBody("{\"message\":\"Not Found\"}")));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            assertEquals("222", sync());

            wireMockServer.verify(1, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void theNewHookKeepsTheSecretUrlAndEventsOfTheShared() throws Exception {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":222}")));

            sync();

            var request = wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst();
            var body = new ObjectMapper().readTree(request.getBodyAsString());
            assertEquals("secret", body.path("config").path("secret").asText());
            assertEquals("https://private.example.com/webhook/v2/" + repoWebhook.getId(), body.path("config").path("url").asText());
            assertEquals("push", body.path("events").get(0).asText());
        }

        @Test
        void raisesTheCreateErrorWhenTheRepositoryCannotBeReached() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(404)));
            wireMockServer.stubFor(post(urlEqualTo(HOOKS)).willReturn(aResponse().withStatus(404)));

            assertThrows(HttpClientErrorException.NotFound.class, this::sync);
        }

        @Test
        void doesNotCreateAnotherHookWhenTheUpdateIsRefusedForPermissions() {
            repoWebhook.setRemoteHookId("111");
            wireMockServer.stubFor(patch(urlEqualTo(HOOKS + "/111")).willReturn(aResponse().withStatus(403)));

            assertThrows(HttpClientErrorException.Forbidden.class, this::sync);

            wireMockServer.verify(0, postRequestedFor(urlEqualTo(HOOKS)));
        }

        @Test
        void createsTheHookWhenNoneIsStored() {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":333}")));

            assertEquals("333", sync());

            wireMockServer.verify(0, patchRequestedFor(urlPathMatching(HOOKS + "/.*")));
        }

        @Test
        void tagEventsSubscribeCreate() throws Exception {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":333}")));

            subjectWithRestClient.createOrUpdateRepoWebhook(repoWebhook, EnumSet.of(WebhookEventType.PUSH), true, true);

            var request = wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst();
            assertThat(new ObjectMapper().readTree(request.getBodyAsString()).path("events").toString())
                    .isEqualTo("[\"push\",\"issue_comment\",\"create\"]");
        }

        @Test
        void modulesAloneSubscribeOnlyCreate() throws Exception {
            wireMockServer.stubFor(post(urlEqualTo(HOOKS))
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody("{\"id\":333}")));

            subjectWithRestClient.createOrUpdateRepoWebhook(repoWebhook, EnumSet.noneOf(WebhookEventType.class),
                    false, true);

            var request = wireMockServer.findAll(postRequestedFor(urlEqualTo(HOOKS))).getFirst();
            assertThat(new ObjectMapper().readTree(request.getBodyAsString()).path("events").toString())
                    .isEqualTo("[\"create\"]");
        }
    }

    @Nested
    class TagEvents {

        private WebhookResult parse(String event, String payload) {
            return subject.parseGitHubPayload(payload, Map.of("x-github-event", event));
        }

        @Test
        void pushOfATagSetsTheTagAndKeepsTheBranchWorkspacesMatchOn() {
            WebhookResult result = parse("push", """
                    {"ref": "refs/tags/v1.2.3", "sender": {"login": "octocat"},
                     "head_commit": {"id": "abc123"}, "commits": []}
                    """);

            assertTrue(result.isValid());
            assertEquals("v1.2.3", result.getTag());
            assertEquals("v1.2.3", result.getBranch());
            assertEquals("push", result.getEvent());
            assertThat(result.isModuleOnly()).isFalse();
        }

        @Test
        void pushOfABranchHasNoTag() {
            WebhookResult result = parse("push", """
                    {"ref": "refs/heads/release/v1", "head_commit": {"id": "abc123"}, "commits": []}
                    """);

            assertTrue(result.isValid());
            assertNull(result.getTag());
            assertEquals("release/v1", result.getBranch());
        }

        @Test
        void createOfATagSetsTheTagForModulesOnly() {
            WebhookResult result = parse("create", """
                    {"ref": "v2.0.0", "ref_type": "tag", "sender": {"login": "octocat"}}
                    """);

            assertTrue(result.isValid());
            assertEquals("v2.0.0", result.getTag());
            assertTrue(result.isModuleOnly());
        }

        @Test
        void createOfABranchIsIgnored() {
            WebhookResult result = parse("create", """
                    {"ref": "feature", "ref_type": "branch"}
                    """);

            assertThat(result.isValid()).isFalse();
            assertNull(result.getTag());
        }

        @Test
        void releaseCreatedSetsTheTag() {
            WebhookResult result = parse("release", """
                    {"action": "created", "repository": {"full_name": "owner/repo"},
                     "release": {"tag_name": "v3.1.0"}}
                    """);

            assertTrue(result.isValid());
            assertTrue(result.isRelease());
            assertEquals("v3.1.0", result.getTag());
            assertEquals("v3.1.0", result.getBranch());
        }
    }

    @Nested
    class LoginPattern {

        @ParameterizedTest
        @ValueSource(strings = {"alice", "alice-smith", "a", "alice_acme", "alice-smith_acme", "github-actions[bot]",
                "abcdefghijklmnopqrstuvwxyzabcdefghijklm_shortcode"})
        void acceptsGitHubLogins(String login) {
            assertTrue(GitHubWebhookService.GITHUB_LOGIN.matcher(login).matches(), login);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "-alice", "_alice", "alice/../admin", "..", "alice?x=1", "alice#x", "alice%2F",
                "alice acme", "alice.acme", "alice[bot]x"})
        void rejectsAnythingThatCouldChangeThePath(String login) {
            assertFalse(GitHubWebhookService.GITHUB_LOGIN.matcher(login).matches(), login);
        }
    }

    @Nested
    class PullRequestReviewDecision {

        WireMockServer wireMockServer;
        GitHubWebhookService reviewSubject;
        Vcs vcs;

        @BeforeEach
        void setUp() throws Exception {
            wireMockServer = new WireMockServer(options().dynamicPort());
            wireMockServer.start();
            TokenService tokenService = mock(TokenService.class);
            when(tokenService.getAccessToken(any(String[].class), any())).thenReturn("test-token");
            reviewSubject = new GitHubWebhookService(new ObjectMapper(), tokenService);
            reviewSubject.setWebhookRestClient(
                    RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
            vcs = new Vcs();
            vcs.setApiUrl("http://localhost:" + wireMockServer.port());
        }

        @AfterEach
        void tearDown() {
            wireMockServer.stop();
        }

        private void stubGraphql(String body) {
            wireMockServer.stubFor(post(urlEqualTo("/graphql")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(body)));
        }

        @Test
        void readsTheReviewDecisionAndHeadOfThePullRequest() throws Exception {
            stubGraphql("{\"data\":{\"repository\":{\"pullRequest\":"
                    + "{\"reviewDecision\":\"APPROVED\",\"headRefOid\":\"abc123\",\"state\":\"OPEN\"}}}}");

            var approval = reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12);

            assertTrue(approval.isPresent());
            assertTrue(approval.get().approved());
            assertEquals("APPROVED", approval.get().decision());
            assertEquals("abc123", approval.get().headSha());
            assertTrue(approval.get().open());
            var request = new ObjectMapper().readTree(
                    wireMockServer.findAll(postRequestedFor(urlEqualTo("/graphql"))).getFirst().getBodyAsString());
            assertEquals("owner", request.path("variables").path("owner").asText());
            assertEquals("repo", request.path("variables").path("name").asText());
            assertEquals(12, request.path("variables").path("number").asInt());
        }

        @Test
        void readsTheStateOfAClosedPullRequest() {
            stubGraphql("{\"data\":{\"repository\":{\"pullRequest\":"
                    + "{\"reviewDecision\":\"APPROVED\",\"headRefOid\":\"abc123\",\"state\":\"CLOSED\"}}}}");

            var approval = reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12);

            assertTrue(approval.isPresent());
            assertEquals("CLOSED", approval.get().state());
            assertFalse(approval.get().open());
        }

        @Test
        void aNullDecisionIsNotApproved() {
            stubGraphql("{\"data\":{\"repository\":{\"pullRequest\":"
                    + "{\"reviewDecision\":null,\"headRefOid\":\"abc123\"}}}}");

            var approval = reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
            assertEquals("no review required", approval.get().decision());
        }

        @Test
        void reviewRequiredIsNotApproved() {
            stubGraphql("{\"data\":{\"repository\":{\"pullRequest\":"
                    + "{\"reviewDecision\":\"REVIEW_REQUIRED\",\"headRefOid\":\"abc123\"}}}}");

            var approval = reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12);

            assertTrue(approval.isPresent());
            assertFalse(approval.get().approved());
        }

        @Test
        void isEmptyWhenGraphqlReturnsErrors() {
            stubGraphql("{\"data\":{\"repository\":{\"pullRequest\":null}},"
                    + "\"errors\":[{\"type\":\"FORBIDDEN\",\"message\":\"Resource not accessible by integration\"}]}");

            assertTrue(reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12)
                    .isEmpty());
        }

        @Test
        void isEmptyWhenGitHubRefuses() {
            wireMockServer.stubFor(post(urlEqualTo("/graphql")).willReturn(aResponse().withStatus(401)));

            assertTrue(reviewSubject.getPullRequestApproval(vcs, "https://github.com/owner/repo", 12)
                    .isEmpty());
        }

        @ParameterizedTest
        @MethodSource("graphqlUrls")
        void derivesTheGraphqlEndpointFromTheRestApiUrl(String apiUrl, String expected) {
            assertEquals(expected, GitHubWebhookService.graphqlUrl(apiUrl));
        }

        @ParameterizedTest
        @ValueSource(strings = {"https://api.github.com", "https://ghe.example.com/api/v3/"})
        void allowsTheGraphqlEndpointOfTheConfiguredOrigin(String apiUrl) {
            assertTrue(GitHubWebhookService.isAllowedGraphqlUrl(apiUrl, GitHubWebhookService.graphqlUrl(apiUrl)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"https://api.github.com?x=1", "https://api.github.com/#frag",
                "https://user@api.github.com", "https://api.github.com/../evil", "not a url"})
        void blocksAGraphqlUrlThatIsNotAPlainEndpoint(String apiUrl) {
            assertFalse(GitHubWebhookService.isAllowedGraphqlUrl(apiUrl, GitHubWebhookService.graphqlUrl(apiUrl)));
        }

        @Test
        void blocksAGraphqlUrlOnAnotherOrigin() {
            assertFalse(GitHubWebhookService.isAllowedGraphqlUrl("https://api.github.com", "https://evil.example/graphql"));
        }

        static Stream<Arguments> graphqlUrls() {
            return Stream.of(
                    Arguments.of("https://api.github.com", "https://api.github.com/graphql"),
                    Arguments.of("https://api.github.com/", "https://api.github.com/graphql"),
                    Arguments.of("https://ghe.example.com/api/v3", "https://ghe.example.com/api/graphql"),
                    Arguments.of("https://ghe.example.com/api/v3/", "https://ghe.example.com/api/graphql"));
        }
    }

    @Nested
    class DeleteWebhookContract {

        @Test
        void returnsTrueOn2xxAnd404AndFalseWhenTokenMissing() throws Exception {
            var server = new WireMockServer(options().dynamicPort());
            server.start();
            try {
                TokenService tokenService = mock(TokenService.class);
                when(tokenService.getAccessToken(any(String[].class), any())).thenReturn("gh-token");
                GitHubWebhookService localSubject = new GitHubWebhookService(new ObjectMapper(), tokenService);
                localSubject.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());

                Vcs vcs = new Vcs();
                vcs.setApiUrl(server.baseUrl());
                vcs.setAccessToken("gh-token");
                Workspace workspace = new Workspace();
                workspace.setSource(server.baseUrl() + "/owner/repo");
                workspace.setVcs(vcs);

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/repos/owner/repo/hooks/1000"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(204)));
                assertTrue(localSubject.deleteWebhook(workspace, "1000"));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/repos/owner/repo/hooks/4040"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(404)));
                assertTrue(localSubject.deleteWebhook(workspace, "4040"));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/repos/owner/repo/hooks/5000"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(500)));
                assertThrows(org.springframework.web.client.HttpServerErrorException.InternalServerError.class,
                        () -> localSubject.deleteWebhook(workspace, "5000"));

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/repos/owner/repo/hooks/3040"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(304)));
                assertFalse(localSubject.deleteWebhook(workspace, "3040"));
            } finally {
                server.stop();
            }
        }
    }
}
