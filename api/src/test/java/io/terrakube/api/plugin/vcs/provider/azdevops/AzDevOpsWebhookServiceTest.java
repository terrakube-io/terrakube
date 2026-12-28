package io.terrakube.api.plugin.vcs.provider.azdevops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService.ChangesPage;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

public class AzDevOpsWebhookServiceTest {

    private final AzDevOpsWebhookService subject = new AzDevOpsWebhookService(Vcs::getAccessToken, new ObjectMapper(), null);

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnSuccess() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.completed,
                "Plan: 2 to add, 0 to change, 1 to destroy.");

        assertEquals("Your task has been completed successfully. Plan: 2 to add, 0 to change, 1 to destroy.",
                description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenNull() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.completed, null);

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionOmitsSummaryWhenBlank() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.completed, "   ");

        assertEquals("Your task has been completed successfully.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnFailure() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.failed,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task has failed. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void buildCommitStatusDescriptionAppendsRunSummaryOnError() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.unknown,
                "Plan: 1 to add, 0 to change, 0 to destroy.");

        assertEquals("Your task ran into errors. Plan: 1 to add, 0 to change, 0 to destroy.", description);
    }

    @Test
    public void buildCommitStatusDescriptionDefaultsToQueueMessage() {
        String description = AzDevOpsWebhookService.buildCommitStatusDescription(JobStatus.queue, null);

        assertEquals("Your task is in Terrakube queue.", description);
    }

    @Test
    public void parseAzDevOpsPayloadPullRequestParsesSourceAndTargetBranch() {
        String payload = """
                {
                  "eventType": "git.pullrequest.created",
                  "resource": {
                    "pullRequestId": 10,
                    "sourceRefName": "refs/heads/feature/azure",
                    "targetRefName": "refs/heads/main",
                    "lastMergeSourceCommit": {"commitId": "commit123"},
                    "createdBy": {"displayName": "Azure User"}
                  }
                }
                """;
        WebhookResult result = subject.parseAzDevOpsPayload(payload, Map.of());
        assertEquals("pull_request", result.getEvent());
        assertEquals("feature/azure", result.getBranch());
        assertEquals("main", result.getBaseBranch());
        assertEquals(10, result.getPrNumber());
    }

    @Test
    public void parseAzDevOpsPayloadPullRequestCommentParsesSourceAndTargetBranch() {
        String payload = """
                {
                  "eventType": "ms.vss-code.git-pullrequest-comment-event",
                  "resource": {
                    "comment": {
                      "content": "terrakube apply",
                      "author": {"displayName": "Azure User"}
                    },
                    "pullRequest": {
                      "pullRequestId": 10,
                      "sourceRefName": "refs/heads/feature/azure",
                      "targetRefName": "refs/heads/main",
                      "lastMergeSourceCommit": {"commitId": "commit123"}
                    }
                  }
                }
                """;
        WebhookResult result = subject.parseAzDevOpsPayload(payload, Map.of());
        assertTrue(result.isPrComment());
        assertEquals("apply", result.getCommentCommand());
        assertEquals("feature/azure", result.getBranch());
        assertEquals("main", result.getBaseBranch());
    }

    @Test
    public void parseAzDevOpsPayloadPullRequestHandlesMissingTargetRefNameGracefully() {
        String payload = """
                {
                  "eventType": "git.pullrequest.created",
                  "resource": {
                    "pullRequestId": 10,
                    "sourceRefName": "refs/heads/feature/azure",
                    "lastMergeSourceCommit": {"commitId": "commit123"}
                  }
                }
                """;
        WebhookResult result = subject.parseAzDevOpsPayload(payload, Map.of());
        assertEquals("pull_request", result.getEvent());
        assertEquals("feature/azure", result.getBranch());
        assertNull(result.getBaseBranch());
    }

    @Test
    public void parseAzDevOpsPayloadPullRequestCommentHandlesMissingTargetRefNameGracefully() {
        String payload = """
                {
                  "eventType": "ms.vss-code.git-pullrequest-comment-event",
                  "resource": {
                    "comment": {
                      "content": "terrakube plan",
                      "author": {"displayName": "Azure User"}
                    },
                    "pullRequest": {
                      "pullRequestId": 10,
                      "sourceRefName": "refs/heads/feature/azure",
                      "lastMergeSourceCommit": {"commitId": "commit123"}
                    }
                  }
                }
                """;
        WebhookResult result = subject.parseAzDevOpsPayload(payload, Map.of());
        assertTrue(result.isPrComment());
        assertEquals("feature/azure", result.getBranch());
        assertNull(result.getBaseBranch());
    }

    @Test
    public void stripRefPrefixNormalizesBranchAndTagRefs() {
        assertEquals("main", subject.stripRefPrefix("refs/heads/main"));
        assertEquals("v1.0", subject.stripRefPrefix("refs/tags/v1.0"));
        assertEquals("feature/azure", subject.stripRefPrefix("feature/azure"));
        assertNull(subject.stripRefPrefix(null));
    }

    @Test
    public void processWebhookDoesNotCallFetchPrTargetBranchWhenFlagIsFalse() {
        WebhookProperties properties = new WebhookProperties();
        properties.setPrBaseBranchFilter(false);
        AzDevOpsWebhookService service = Mockito.spy(new AzDevOpsWebhookService(Vcs::getAccessToken, new ObjectMapper(), null, properties));
        Mockito.doReturn(new ArrayList<>()).when(service).getPullRequestChanges(any(), any(), any(), anyInt());
        Mockito.doReturn("main").when(service).fetchPrTargetBranch(any(), any(), any(), anyInt());

        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setSource("https://dev.azure.com/myorg/myproject/_git/myrepo");
        Vcs vcs = new Vcs();
        workspace.setVcs(vcs);

        String payload = """
                {
                  "eventType": "git.pullrequest.created",
                  "resource": {
                    "pullRequestId": 10,
                    "sourceRefName": "refs/heads/feature/azure",
                    "lastMergeSourceCommit": {"commitId": "commit123"},
                    "repository": {"id": "repo-id-123"}
                  }
                }
                """;

        String token = "dummyToken";
        WebhookResult result = service.processWebhook(payload, Map.of("x-terrakube-token", token), token, workspace);

        assertEquals("pull_request", result.getEvent());
        assertEquals("feature/azure", result.getBranch());
        assertNull(result.getBaseBranch());
        Mockito.verify(service, Mockito.never()).fetchPrTargetBranch(any(), any(), any(), anyInt());
    }

    @Test
    public void processWebhookCallsFetchPrTargetBranchWhenFlagIsTrueAndTargetMissing() {
        WebhookProperties properties = new WebhookProperties();
        properties.setPrBaseBranchFilter(true);
        AzDevOpsWebhookService service = Mockito.spy(new AzDevOpsWebhookService(Vcs::getAccessToken, new ObjectMapper(), null, properties));
        Mockito.doReturn(new ArrayList<>()).when(service).getPullRequestChanges(any(), any(), any(), anyInt());
        Mockito.doReturn("main").when(service).fetchPrTargetBranch(any(), any(), any(), anyInt());

        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setSource("https://dev.azure.com/myorg/myproject/_git/myrepo");
        Vcs vcs = new Vcs();
        workspace.setVcs(vcs);

        String payload = """
                {
                  "eventType": "git.pullrequest.created",
                  "resource": {
                    "pullRequestId": 10,
                    "sourceRefName": "refs/heads/feature/azure",
                    "lastMergeSourceCommit": {"commitId": "commit123"},
                    "repository": {"id": "repo-id-123"}
                  }
                }
                """;

        String token = "dummyToken";
        WebhookResult result = service.processWebhook(payload, Map.of("x-terrakube-token", token), token, workspace);

        assertEquals("pull_request", result.getEvent());
        assertEquals("feature/azure", result.getBranch());
        assertEquals("main", result.getBaseBranch());
        Mockito.verify(service, Mockito.times(1)).fetchPrTargetBranch(any(), any(), any(), anyInt());
    }

    @Test
    public void fetchPrTargetBranchParsesTargetRefNameAndStripsPrefix() {
        AzDevOpsWebhookService service = Mockito.spy(new AzDevOpsWebhookService(Vcs::getAccessToken, new ObjectMapper(), null));
        Vcs vcs = new Vcs();
        vcs.setAccessToken("token123");

        String prResponseJson = """
                {
                  "pullRequestId": 42,
                  "targetRefName": "refs/heads/release/2.0",
                  "sourceRefName": "refs/heads/feature/login"
                }
                """;
        Mockito.doReturn(ResponseEntity.ok(prResponseJson))
                .when(service).callAzureApi(eq(vcs), eq(""), anyString(), eq(HttpMethod.GET));

        String target = service.fetchPrTargetBranch(vcs, "https://dev.azure.com/myorg/myproject/_git/myrepo", "repo-id-123", 42);
        assertEquals("release/2.0", target);
    }

    @Test
    public void fetchPrTargetBranchHandlesMissingOrInvalidTargetRefName() {
        AzDevOpsWebhookService service = Mockito.spy(new AzDevOpsWebhookService(Vcs::getAccessToken, new ObjectMapper(), null));
        Vcs vcs = new Vcs();
        vcs.setAccessToken("token123");

        // When Azure API returns 404
        Mockito.doReturn(ResponseEntity.status(404).body("Not found"))
                .when(service).callAzureApi(eq(vcs), eq(""), anyString(), eq(HttpMethod.GET));

        String target = service.fetchPrTargetBranch(vcs, "https://dev.azure.com/myorg/myproject/_git/myrepo", "repo-id-123", 42);
        assertNull(target);

        // When JSON has no targetRefName
        Mockito.doReturn(ResponseEntity.ok("{\"pullRequestId\": 42}"))
                .when(service).callAzureApi(eq(vcs), eq(""), anyString(), eq(HttpMethod.GET));

        target = service.fetchPrTargetBranch(vcs, "https://dev.azure.com/myorg/myproject/_git/myrepo", "repo-id-123", 42);
        assertNull(target);
    }

    @Nested
    class TagEvents {

        private static final String PUSH = """
                {"eventType": "git.push", "resource": {"refUpdates": [{"name": "%s", "newObjectId": "abc123"}],
                  "pushedBy": {"uniqueName": "jane@example.com"}}}
                """;

        @Test
        void tagPushSetsTheTag() {
            WebhookResult result = subject.parseAzDevOpsPayload(PUSH.formatted("refs/tags/v2.1.0"), Map.of());

            assertTrue(result.isValid());
            assertEquals("v2.1.0", result.getTag());
            assertEquals("release", result.getEvent());
        }

        @Test
        void branchPushHasNoTag() {
            WebhookResult result = subject.parseAzDevOpsPayload(PUSH.formatted("refs/heads/main"), Map.of());

            assertEquals("push", result.getEvent());
            assertNull(result.getTag());
        }

        @Test
        void tagEventsSubscribeToPushes() {
            assertThat(AzDevOpsWebhookService.resolveAzureEventTypesFromSet(
                    EnumSet.of(WebhookEventType.PULL_REQUEST), true))
                    .containsExactlyInAnyOrder("git.push", "git.pullrequest.created", "git.pullrequest.updated");
            assertThat(AzDevOpsWebhookService.resolveAzureEventTypesFromSet(
                    EnumSet.of(WebhookEventType.PULL_REQUEST), false))
                    .doesNotContain("git.push");
        }
    }

    @Nested
    class ParseChangesPage {

        @Test
        void collectsFilePathsAndStripsTheLeadingSlash() throws Exception {
            String body = "{\"changeEntries\":["
                    + "{\"item\":{\"path\":\"/modules/network/main.tf\",\"gitObjectType\":\"blob\"},\"changeType\":\"edit\"},"
                    + "{\"item\":{\"path\":\"/modules/database/main.tf\",\"gitObjectType\":\"blob\"},\"changeType\":\"add\"}"
                    + "]}";

            ChangesPage page = subject.parseChangesPage(body);

            assertThat(page.files()).containsExactly("modules/network/main.tf", "modules/database/main.tf");
            assertThat(page.nextTop()).isZero();
            assertThat(page.nextSkip()).isZero();
        }

        @Test
        void skipsFolderEntries() throws Exception {
            String body = "{\"changeEntries\":["
                    + "{\"item\":{\"path\":\"/modules\",\"isFolder\":true,\"gitObjectType\":\"tree\"},\"changeType\":\"edit\"},"
                    + "{\"item\":{\"path\":\"/modules/network/main.tf\",\"gitObjectType\":\"blob\"},\"changeType\":\"edit\"}"
                    + "]}";

            ChangesPage page = subject.parseChangesPage(body);

            assertThat(page.files()).containsExactly("modules/network/main.tf");
        }

        @Test
        void reportsNextTopAndNextSkipWhenAnotherPageIsAvailable() throws Exception {
            String body = "{\"changeEntries\":[],\"nextTop\":100,\"nextSkip\":100}";

            ChangesPage page = subject.parseChangesPage(body);

            assertThat(page.nextTop()).isEqualTo(100);
            assertThat(page.nextSkip()).isEqualTo(100);
        }

        @Test
        void nextTopAndNextSkipAreBothZeroWhenAbsent() throws Exception {
            String body = "{\"changeEntries\":[]}";

            ChangesPage page = subject.parseChangesPage(body);

            assertThat(page.nextTop()).isZero();
            assertThat(page.nextSkip()).isZero();
        }
    }

    @Nested
    class DeleteWebhookContract {

        @Test
        void returnsTrueOn2xxAnd404AndFalseOnServerErrors() {
            var server = new com.github.tomakehurst.wiremock.WireMockServer(
                    com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort());
            server.start();
            try {
                AzDevOpsWebhookService localSubject = new AzDevOpsWebhookService(Vcs::getAccessToken,
                        new ObjectMapper(), null, new WebhookProperties());
                localSubject.setWebhookRestClient(io.terrakube.api.plugin.http.RestClientFactory.builder(
                        new org.springframework.http.client.HttpComponentsClientHttpRequestFactory()).build());
                Vcs vcs = new Vcs();
                vcs.setVcsType(io.terrakube.api.rs.vcs.VcsType.AZURE_DEVOPS);
                vcs.setAccessToken("pat-token");
                Workspace workspace = new Workspace();
                workspace.setSource(server.baseUrl() + "/myorg/myproj/_git/myrepo");
                workspace.setVcs(vcs);

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(
                                "/myorg/_apis/hooks/subscriptions/sub-ok?api-version=7.1"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(204)));
                assertThat(localSubject.deleteWebhook(workspace, "sub-ok")).isTrue();

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(
                                "/myorg/_apis/hooks/subscriptions/sub-404?api-version=7.1"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(404)));
                assertThat(localSubject.deleteWebhook(workspace, "sub-404")).isTrue();

                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.delete(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo(
                                "/myorg/_apis/hooks/subscriptions/sub-500?api-version=7.1"))
                        .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(500)));
                assertThat(localSubject.deleteWebhook(workspace, "sub-500")).isFalse();

                vcs.setAccessToken("");
                assertThat(localSubject.deleteWebhook(workspace, "sub-ok")).isFalse();
            } finally {
                server.stop();
            }
        }
    }
}
