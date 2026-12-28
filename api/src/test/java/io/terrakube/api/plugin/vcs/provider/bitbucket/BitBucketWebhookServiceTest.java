package io.terrakube.api.plugin.vcs.provider.bitbucket;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

class BitBucketWebhookServiceTest {

    private static final String AUTHOR_UUID = "{d301aafa-d676-4ee0-88be-962be7417567}";
    private static final String PERMISSIONS_PATH = "/workspaces/owner/permissions/repositories/repo";

    private WireMockServer server;
    private BitBucketWebhookService subject;
    private Job job;

    @BeforeEach
    void setUp() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        subject = new BitBucketWebhookService(Vcs::getAccessToken, null, new ObjectMapper());
        subject.setWebhookRestClient(RestClientFactory.builder(new HttpComponentsClientHttpRequestFactory()).build());
        ReflectionTestUtils.setField(subject, "webhookBaseUrl", "https://terrakube.example.com");

        Vcs vcs = new Vcs();
        vcs.setApiUrl("http://localhost:" + server.port());
        vcs.setAccessToken("test-token");
        Workspace workspace = new Workspace();
        workspace.setSource("https://bitbucket.org/owner/repo");
        workspace.setName("test-ws");
        workspace.setVcs(vcs);
        job = new Job();
        job.setWorkspace(workspace);
        job.setPrNumber(42);
    }

    @AfterEach
    void tearDown() {
        server.stop();
    }

    @Test
    void tagPushSetsTheTag() {
        String payload = """
                {"push": {"changes": [{"new": {"type": "tag", "name": "v1.5.0",
                  "target": {"hash": "abc123", "author": {"raw": "Jane <jane@example.com>"}}}}]}}
                """;

        WebhookResult result = subject.handleEvent(payload, new WebhookResult(), Map.of("x-event-key", "repo:push"));

        assertEquals("v1.5.0", result.getTag());
        assertTrue(result.isRelease());
    }

    @ParameterizedTest
    @ValueSource(strings = {"✅ Plan: 1 to add. 🟢 create 🔵 update ⚪ unknown", "café 中文 日本語 🚀"})
    void preservesUnicodeWhenCreatingComment(String markdown) throws Exception {
        server.stubFor(post(urlEqualTo("/repositories/owner/repo/pullrequests/42/comments"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":12345}")));

        assertEquals("12345", subject.postPrComment(job, markdown));

        assertUtf8JsonBody(markdown);
    }

    @ParameterizedTest
    @ValueSource(strings = {"✅ Plan: 1 to add. 🟢 create 🔵 update ⚪ unknown", "café 中文 日本語 🚀"})
    void preservesUnicodeWhenUpdatingComment(String markdown) throws Exception {
        server.stubFor(put(urlEqualTo("/repositories/owner/repo/pullrequests/42/comments/12345"))
                .willReturn(aResponse().withStatus(200)));

        assertTrue(subject.updatePrComment(job, "12345", markdown));

        assertUtf8JsonBody(markdown);
    }

    @Test
    void pullRequestParsesSourceAndDestinationBranches() {
        String payload = """
                {
                  "pullrequest": {
                    "id": 15,
                    "source": {
                      "branch": {"name": "feature/branch"},
                      "commit": {"hash": "abc1234"}
                    },
                    "destination": {
                      "branch": {"name": "main"}
                    }
                  }
                }
                """;
        WebhookResult result = subject.handleEvent(payload,
                new WebhookResult(), Map.of("x-event-key", "pullrequest:created"));

        assertEquals("pull_request", result.getEvent());
        assertEquals(15, result.getPrNumber());
        assertEquals("feature/branch", result.getBranch());
        assertEquals("main", result.getBaseBranch());
        assertEquals("abc1234", result.getCommit());
    }

    @Test
    void pullRequestCommentParsesSourceAndDestinationBranches() {
        String payload = """
                {
                  "comment": {
                    "id": 99,
                    "content": {"raw": "terrakube plan"},
                    "user": {"display_name": "Bitbucket User"}
                  },
                  "pullrequest": {
                    "id": 15,
                    "source": {
                      "branch": {"name": "feature/branch"},
                      "commit": {"hash": "abc1234"}
                    },
                    "destination": {
                      "branch": {"name": "develop"}
                    }
                  }
                }
                """;
        WebhookResult result = subject.handleEvent(payload,
                new WebhookResult(), Map.of("x-event-key", "pullrequest:comment_created"));

        assertTrue(result.isPrComment());
        assertEquals("plan", result.getCommentCommand());
        assertEquals("feature/branch", result.getBranch());
        assertEquals("develop", result.getBaseBranch());
    }

    @Test
    void pullRequestCommentKeepsTheAuthorUuidForThePermissionCheck() {
        String payload = """
                {
                  "comment": {
                    "id": 99,
                    "content": {"raw": "terrakube apply"},
                    "user": {"display_name": "Jane Doe", "uuid": "%s", "account_id": "557058:jane"}
                  },
                  "pullrequest": {
                    "id": 15,
                    "source": {"branch": {"name": "feature/branch"}, "commit": {"hash": "abc1234"}},
                    "destination": {"branch": {"name": "main"}}
                  }
                }
                """.formatted(AUTHOR_UUID);
        WebhookResult result = subject.handleEvent(payload,
                new WebhookResult(), Map.of("x-event-key", "pullrequest:comment_created"));

        assertEquals("apply", result.getCommentCommand());
        assertEquals("Jane Doe", result.getCreatedBy());
        assertEquals(AUTHOR_UUID, result.getCommentAuthorId());
    }

    @Test
    void repositoryPermissionIsTheEffectivePermissionOfTheUser() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .withQueryParam("q", equalTo("user.uuid=\"" + AUTHOR_UUID + "\""))
                .withQueryParam("pagelen", equalTo("100"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(permissionsPage("\"next\": null", permission(AUTHOR_UUID, "write")))));

        assertEquals(Optional.of("write"), subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID));
        server.verify(getRequestedFor(urlPathEqualTo(PERMISSIONS_PATH))
                .withHeader(HttpHeaders.AUTHORIZATION, equalTo("Bearer test-token")));
    }

    @Test
    void repositoryPermissionIsNoneWhenBitbucketListsNoneForTheUser() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(permissionsPage("\"pagelen\": 100"))));

        assertEquals(Optional.of("none"), subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID));
    }

    @Test
    void repositoryPermissionNeverTakesThePermissionOfAnotherUser() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(permissionsPage("\"pagelen\": 100",
                                permission("{00000000-0000-0000-0000-000000000001}", "admin")))));

        assertEquals(Optional.of("none"), subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID));
    }

    @Test
    void repositoryPermissionCannotBeReadWhenTheUserMayBeOnALaterPage() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(permissionsPage(
                                "\"next\": \"http://localhost:%d%s?page=2\"".formatted(server.port(), PERMISSIONS_PATH),
                                permission("{00000000-0000-0000-0000-000000000001}", "admin")))));

        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID).isEmpty());
    }

    @Test
    void repositoryPermissionCannotBeReadWhenBitbucketRefuses() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(403)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"type\": \"error\", \"error\": {\"message\": \"Access denied\"}}")));

        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID).isEmpty());
    }

    @Test
    void repositoryPermissionCannotBeReadWhenTheEntryHasNoPermission() {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(permissionsPage("\"pagelen\": 100", permission(AUTHOR_UUID, "")))));

        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"pagelen\": 100}", "{\"values\": {}}", "not json", ""})
    void repositoryPermissionCannotBeReadFromAnUnexpectedResponse(String body) {
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));

        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID).isEmpty());
    }

    @Test
    void repositoryPermissionCannotBeReadWhenBitbucketCannotBeReached() {
        ReflectionTestUtils.setField(subject, "webhookTimeoutCounter",
                new SimpleMeterRegistry().counter("webhook.timeout"));
        server.stubFor(get(urlPathEqualTo(PERMISSIONS_PATH))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), AUTHOR_UUID).isEmpty());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Jane Doe", "d301aafa-d676-4ee0-88be-962be7417567",
            "{d301aafa-d676-4ee0-88be-962be7417567}\" OR permission=\"admin"})
    void repositoryPermissionIsNotAskedForWhatIsNotAUserUuid(String userUuid) {
        assertTrue(subject.getRepositoryPermission(job.getWorkspace(), userUuid).isEmpty());
        assertTrue(server.getAllServeEvents().isEmpty());
    }

    @Test
    void parseBitBucketPayloadSupportsPushAndStoresDiffUrl() {
        String payload = """
                {
                  "push": {
                    "changes": [
                      {
                        "new": {
                          "type": "branch",
                          "name": "main",
                          "target": {
                            "type": "commit",
                            "hash": "deadbeef",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        },
                        "links": {
                          "diff": {"href": "http://localhost:%d/repositories/owner/repo/diff/deadbeef"}
                        }
                      }
                    ]
                  }
                }
                """.formatted(server.port());

        WebhookResult result = subject.parseBitBucketPayload(payload, Map.of("x-event-key", "repo:push"));

        assertTrue(result.isValid());
        assertEquals("push", result.getEvent());
        assertEquals("main", result.getBranch());
        assertEquals("deadbeef", result.getCommit());
        assertEquals("dev@example.com", result.getCreatedBy());
        assertEquals(JobVia.BITBUCKET.getValue(), result.getVia());
        assertEquals("http://localhost:" + server.port() + "/repositories/owner/repo/diff/deadbeef",
                result.getPrFilesUrl());
    }

    @Test
    void parseBitBucketPayloadRejectsMissingOrUnsupportedEvent() {
        WebhookResult missing = subject.parseBitBucketPayload("{}", Map.of());
        WebhookResult unknown = subject.parseBitBucketPayload("{}", Map.of("x-event-key", "repo:fork"));

        assertFalse(missing.isValid());
        assertFalse(unknown.isValid());
    }

    @Test
    void fetchDiffFileChangesParsesSameOriginDiffAndBlocksCrossOrigin() {
        server.stubFor(get(urlEqualTo("/repositories/owner/repo/diff/123"))
                .willReturn(aResponse().withStatus(200)
                        .withBody("diff --git a/infra/main.tf b/infra/main.tf\n--- a/infra/main.tf\n")));

        Vcs vcs = job.getWorkspace().getVcs();
        List<String> files = subject.fetchDiffFileChanges(vcs,
                "http://localhost:" + server.port() + "/repositories/owner/repo/diff/123");
        List<String> blocked = subject.fetchDiffFileChanges(vcs, "https://attacker.example.com/diff");

        assertEquals(List.of("infra/main.tf"), files);
        assertTrue(blocked.isEmpty());
    }

    @Test
    void createOrUpdateRepoWebhookCreatesSharedV2HookAndUpdatesExisting() throws Exception {
        RepoWebhook repoWebhook = new RepoWebhook();
        repoWebhook.setId(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        repoWebhook.setRepositoryUrl("https://bitbucket.org/owner/repo");
        repoWebhook.setWebhookSecret("bb-secret");
        repoWebhook.setVcs(job.getWorkspace().getVcs());

        server.stubFor(post(urlEqualTo("/repositories/owner/repo/hooks"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"uuid\":\"{bb-hook-uuid}\"}")));

        String createdId = subject.createOrUpdateRepoWebhook(
                repoWebhook, Set.of(WebhookEventType.PUSH, WebhookEventType.PULL_REQUEST), true, false);
        assertEquals("{bb-hook-uuid}", createdId);

        var postBody = new ObjectMapper().readTree(server.getAllServeEvents().getFirst().getRequest().getBody());
        assertEquals("https://terrakube.example.com/webhook/v2/11111111-1111-1111-1111-111111111111",
                postBody.path("url").asText());
        assertEquals("bb-secret", postBody.path("secret").asText());

        repoWebhook.setRemoteHookId("{bb-hook-uuid}");
        server.stubFor(put(urlEqualTo("/repositories/owner/repo/hooks/%7Bbb-hook-uuid%7D"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"uuid\":\"{bb-hook-uuid}\"}")));

        String updatedId = subject.createOrUpdateRepoWebhook(
                repoWebhook, Set.of(WebhookEventType.PUSH), false, true);
        assertEquals("{bb-hook-uuid}", updatedId);
        server.verify(putRequestedFor(urlEqualTo("/repositories/owner/repo/hooks/%7Bbb-hook-uuid%7D")));
    }

    @Test
    void createOrUpdateRepoWebhookRecreatesWhenRemoteHookReturns404AndFailsWhenBlankId() {
        RepoWebhook repoWebhook = new RepoWebhook();
        repoWebhook.setId(UUID.randomUUID());
        repoWebhook.setRepositoryUrl("https://bitbucket.org/owner/repo");
        repoWebhook.setWebhookSecret("bb-secret");
        repoWebhook.setRemoteHookId("stale-hook-id");
        Vcs vcs = job.getWorkspace().getVcs();
        vcs.setVcsType(VcsType.BITBUCKET);
        repoWebhook.setVcs(vcs);

        server.stubFor(put(urlEqualTo("/repositories/owner/repo/hooks/stale-hook-id"))
                .willReturn(aResponse().withStatus(404)));
        server.stubFor(post(urlEqualTo("/repositories/owner/repo/hooks"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"uuid\":\"new-hook-id\"}")));

        String recreatedId = subject.createOrUpdateRepoWebhook(repoWebhook, Set.of(WebhookEventType.PUSH), false, false);
        assertEquals("new-hook-id", recreatedId);
        server.verify(postRequestedFor(urlEqualTo("/repositories/owner/repo/hooks")));

        repoWebhook.setRemoteHookId(null);
        server.stubFor(post(urlEqualTo("/repositories/owner/repo/hooks"))
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{}")));
        assertThrows(IllegalStateException.class,
                () -> subject.createOrUpdateRepoWebhook(repoWebhook, Set.of(WebhookEventType.PUSH), false, false));
    }

    @Test
    void deleteRepoWebhookDeletesRemoteHookWhenPresent() {
        server.stubFor(delete(urlEqualTo("/repositories/owner/repo/hooks/%7Bbb-hook-uuid%7D"))
                .willReturn(aResponse().withStatus(204)));

        RepoWebhook repoWebhook = new RepoWebhook();
        repoWebhook.setId(UUID.randomUUID());
        repoWebhook.setRepositoryUrl("https://bitbucket.org/owner/repo");
        repoWebhook.setRemoteHookId("{bb-hook-uuid}");
        repoWebhook.setVcs(job.getWorkspace().getVcs());

        subject.deleteRepoWebhook(repoWebhook);

        server.verify(deleteRequestedFor(urlEqualTo("/repositories/owner/repo/hooks/%7Bbb-hook-uuid%7D")));
    }

    @Test
    void parseBitBucketPayloadsHandlesMultiChangePushWithFollowTags() {
        String payload = """
                {
                  "push": {
                    "changes": [
                      {
                        "new": {
                          "type": "branch",
                          "name": "main",
                          "target": {
                            "type": "commit",
                            "hash": "deadbeef",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        },
                        "links": {
                          "diff": {"href": "http://localhost:%d/repositories/owner/repo/diff/deadbeef"}
                        }
                      },
                      {
                        "new": {
                          "type": "tag",
                          "name": "v2.1.0",
                          "target": {
                            "type": "commit",
                            "hash": "deadbeef",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        }
                      }
                    ]
                  }
                }
                """.formatted(server.port());

        List<WebhookResult> results = subject.parseBitBucketPayloads(payload, Map.of("x-event-key", "repo:push"));

        assertEquals(2, results.size());

        WebhookResult pushResult = results.get(0);
        assertTrue(pushResult.isValid());
        assertEquals("push", pushResult.getEvent());
        assertEquals("main", pushResult.getBranch());
        assertEquals("deadbeef", pushResult.getCommit());
        assertFalse(pushResult.isRelease());
        assertEquals("http://localhost:" + server.port() + "/repositories/owner/repo/diff/deadbeef",
                pushResult.getPrFilesUrl());

        WebhookResult releaseResult = results.get(1);
        assertTrue(releaseResult.isValid());
        assertEquals("release", releaseResult.getEvent());
        assertEquals("v2.1.0", releaseResult.getTag());
        assertTrue(releaseResult.isRelease());
        assertEquals("deadbeef", releaseResult.getCommit());
    }

    @Test
    void parseBitBucketPayloadsHandlesMultiBranchPush() {
        String payload = """
                {
                  "push": {
                    "changes": [
                      {
                        "new": {
                          "type": "branch",
                          "name": "feature-a",
                          "target": {
                            "type": "commit",
                            "hash": "aaa111",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        },
                        "links": {
                          "diff": {"href": "http://localhost:%d/repositories/owner/repo/diff/aaa111"}
                        }
                      },
                      {
                        "new": {
                          "type": "branch",
                          "name": "feature-b",
                          "target": {
                            "type": "commit",
                            "hash": "bbb222",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        },
                        "links": {
                          "diff": {"href": "http://localhost:%d/repositories/owner/repo/diff/bbb222"}
                        }
                      }
                    ]
                  }
                }
                """.formatted(server.port(), server.port());

        List<WebhookResult> results = subject.parseBitBucketPayloads(payload, Map.of("x-event-key", "repo:push"));

        assertEquals(2, results.size());

        assertTrue(results.get(0).isValid());
        assertEquals("push", results.get(0).getEvent());
        assertEquals("feature-a", results.get(0).getBranch());
        assertEquals("aaa111", results.get(0).getCommit());
        assertEquals("http://localhost:" + server.port() + "/repositories/owner/repo/diff/aaa111",
                results.get(0).getPrFilesUrl());

        assertTrue(results.get(1).isValid());
        assertEquals("push", results.get(1).getEvent());
        assertEquals("feature-b", results.get(1).getBranch());
        assertEquals("bbb222", results.get(1).getCommit());
        assertEquals("http://localhost:" + server.port() + "/repositories/owner/repo/diff/bbb222",
                results.get(1).getPrFilesUrl());
    }

    @Test
    void parseBitBucketPayloadsHandlesMultiTagAndDeleteOnlyPushes() {
        String multiTagPayload = """
                {
                  "push": {
                    "changes": [
                      {
                        "new": {
                          "type": "tag",
                          "name": "vpc-v1.0",
                          "target": {"type": "commit", "hash": "111aaa", "author": {"raw": "Dev <dev@example.com>"}}
                        }
                      },
                      {
                        "new": {
                          "type": "tag",
                          "name": "eks-v2.0",
                          "target": {"type": "commit", "hash": "222bbb", "author": {"raw": "Dev <dev@example.com>"}}
                        }
                      }
                    ]
                  }
                }
                """;

        List<WebhookResult> tagResults = subject.parseBitBucketPayloads(
                multiTagPayload, Map.of("x-event-key", "repo:push"));
        assertEquals(2, tagResults.size());
        assertEquals("vpc-v1.0", tagResults.get(0).getTag());
        assertTrue(tagResults.get(0).isRelease());
        assertEquals("eks-v2.0", tagResults.get(1).getTag());
        assertTrue(tagResults.get(1).isRelease());

        String deleteOnlyPayload = """
                {
                  "push": {
                    "changes": [
                      {
                        "old": {"type": "branch", "name": "stale-branch"},
                        "new": null
                      }
                    ]
                  }
                }
                """;

        List<WebhookResult> deleteResults = subject.parseBitBucketPayloads(
                deleteOnlyPayload, Map.of("x-event-key", "repo:push"));
        assertTrue(deleteResults.isEmpty());
    }

    @Test
    void parseBitBucketPayloadFallsBackToCommitDiffOnNewBranchPush() {
        String repoSelfPayload = """
                {
                  "repository": {
                    "links": {
                      "self": {"href": "http://localhost:%d/repositories/owner/repo/"}
                    }
                  },
                  "push": {
                    "changes": [
                      {
                        "old": null,
                        "new": {
                          "type": "branch",
                          "name": "new-branch",
                          "target": {
                            "type": "commit",
                            "hash": "ddd444",
                            "author": {"raw": "Dev <dev@example.com>"}
                          }
                        }
                      }
                    ]
                  }
                }
                """.formatted(server.port());

        WebhookResult selfResult = subject.parseBitBucketPayload(repoSelfPayload, Map.of("x-event-key", "repo:push"));
        assertEquals("http://localhost:" + server.port() + "/repositories/owner/repo/diff/ddd444",
                selfResult.getPrFilesUrl());
    }

    @Test
    void v1HandleEventPrefersBranchPushWhenTagPrecedesBranchInChanges() {
        String payload = """
                {
                  "push": {
                    "changes": [
                      {
                        "new": {
                          "type": "tag",
                          "name": "v1.0.0",
                          "target": {"type": "commit", "hash": "deadbeef", "author": {"raw": "Dev <dev@example.com>"}}
                        }
                      },
                      {
                        "new": {
                          "type": "branch",
                          "name": "main",
                          "target": {"type": "commit", "hash": "deadbeef", "author": {"raw": "Dev <dev@example.com>"}}
                        },
                        "links": {
                          "diff": {"href": "http://localhost:%d/repositories/owner/repo/diff/deadbeef"}
                        }
                      }
                    ]
                  }
                }
                """.formatted(server.port());

        List<WebhookResult> v2Results = subject.parseBitBucketPayloads(payload, Map.of("x-event-key", "repo:push"));
        assertEquals(2, v2Results.size());
        assertEquals("release", v2Results.get(0).getEvent());
        assertEquals("push", v2Results.get(1).getEvent());

        WebhookResult base = new WebhookResult();
        base.setValid(true);
        WebhookResult v1Result = subject.handleEvent(payload, base, Map.of("x-event-key", "repo:push"));
        assertTrue(v1Result.isValid());
        assertEquals("push", v1Result.getEvent());
        assertEquals("main", v1Result.getBranch());
        assertEquals("v1.0.0", v1Result.getTag());
        assertFalse(v1Result.isRelease());
    }

    @Test
    void deleteWebhookReturnsTrueOn2xxAnd404AndFalseWhenNullResponse() {
        Workspace workspace = job.getWorkspace();
        server.stubFor(delete(urlEqualTo("/repositories/owner/repo/hooks/%7Bhook-ok%7D"))
                .willReturn(aResponse().withStatus(204)));
        assertTrue(subject.deleteWebhook(workspace, "{hook-ok}"));

        server.stubFor(delete(urlEqualTo("/repositories/owner/repo/hooks/%7Bhook-404%7D"))
                .willReturn(aResponse().withStatus(404)));
        assertTrue(subject.deleteWebhook(workspace, "{hook-404}"));

        assertFalse(subject.deleteWebhook(workspace, "https://evil.example.com/repositories/owner/repo/hooks/1234"));
    }

    private void assertUtf8JsonBody(String markdown) throws Exception {
        assertEquals(1, server.getAllServeEvents().size());
        var request = server.getAllServeEvents().getFirst().getRequest();
        assertEquals(markdown, new ObjectMapper().readTree(request.getBody()).path("content").path("raw").asText());
        assertTrue(MediaType.APPLICATION_JSON.isCompatibleWith(
                MediaType.parseMediaType(request.getHeader(HttpHeaders.CONTENT_TYPE))));
    }

    private static String permissionsPage(String paging, String... permissions) {
        return "{%s, \"values\": [%s]}".formatted(paging, String.join(",", permissions));
    }

    private static String permission(String userUuid, String permission) {
        return """
                {"type": "repository_permission", "permission": "%s",
                 "user": {"type": "user", "uuid": "%s", "display_name": "Someone"},
                 "repository": {"type": "repository", "full_name": "owner/repo"}}
                """.formatted(permission, userUuid);
    }
}
