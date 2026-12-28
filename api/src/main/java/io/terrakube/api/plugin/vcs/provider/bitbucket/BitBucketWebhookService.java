package io.terrakube.api.plugin.vcs.provider.bitbucket;

import io.terrakube.api.plugin.vcs.OAuthTokenReader;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.reactive.function.client.WebClient;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.plugin.vcs.WebhookServiceBase;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.workspace.Workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.util.DefaultUriBuilderFactory;
import reactor.core.publisher.Mono;

import java.io.BufferedReader;
import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Slf4j
public class BitBucketWebhookService extends WebhookServiceBase {
    private final OAuthTokenReader tokens;

    private static final String PATH_COMMENT = "comment";
    private static final int MAX_DIFF_REDIRECTS = 3;
    private static final Duration DIFF_FETCH_TIMEOUT = Duration.ofSeconds(10);
    /** A Bitbucket Cloud user UUID as webhooks send it, braces included. */
    private static final Pattern BITBUCKET_USER_UUID =
            Pattern.compile("\\{\\p{XDigit}{8}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{12}\\}");

    private final ObjectMapper objectMapper;
    private final WebClient.Builder webClientBuilder;
    private final ReactorClientHttpConnector webClientConnector;

    @Value("#{@publicUrls.webhookBaseUrl()}")
    private String webhookBaseUrl;

    private WorkspaceRepository workspaceRepository;

    @Autowired
    public BitBucketWebhookService(OAuthTokenReader tokens, WorkspaceRepository workspaceRepository, ObjectMapper objectMapper,
            WebClient.Builder webClientBuilder) {
        this.tokens = tokens;
        this.objectMapper = objectMapper;
        this.workspaceRepository = workspaceRepository;
        this.webClientBuilder = webClientBuilder;
        this.webClientConnector = ReactorNettyWebClientFactory.connector(DIFF_FETCH_TIMEOUT);
    }

    public BitBucketWebhookService(OAuthTokenReader tokens, WorkspaceRepository workspaceRepository, ObjectMapper objectMapper) {
        this(tokens, workspaceRepository, objectMapper, WebClient.builder());
    }

    public WebhookResult processWebhook(String jsonPayload, Map<String, String> headers, String token) {
        return handleWebhook(jsonPayload, headers, token, "x-hub-signature", JobVia.BITBUCKET.getValue(), this::handleEvent);
    }

    public WebhookResult parseBitBucketPayload(String jsonPayload, Map<String, String> headers) {
        List<WebhookResult> results = parseBitBucketPayloads(jsonPayload, headers);
        if (!results.isEmpty()) {
            return results.getFirst();
        }
        WebhookResult empty = new WebhookResult();
        empty.setBranch("");
        empty.setVia(JobVia.BITBUCKET.getValue());
        empty.setValid(false);
        return empty;
    }

    public List<WebhookResult> parseBitBucketPayloads(String jsonPayload, Map<String, String> headers) {
        WebhookResult result = new WebhookResult();
        result.setBranch("");
        result.setVia(JobVia.BITBUCKET.getValue());
        result.setValid(true);
        try {
            String event = headers.get("x-event-key");
            log.info("Bitbucket event: {}", event);
            if ("repo:push".equals(event)) {
                return handlePushEventResults(jsonPayload, result);
            }
            return List.of(handleEvent(jsonPayload, result, headers));
        } catch (Exception e) {
            log.error("Error processing Bitbucket webhook payload", e);
            result.setValid(false);
            return List.of(result);
        }
    }

    public WebhookResult handleEvent(String jsonPayload, WebhookResult result, Map<String, String> headers) {
        // Extract event
        String event = headers.get("x-event-key");
        log.info("Bitbucket event: {}", event);

        if ("repo:push".equals(event)) {
            return handlePushEvent(jsonPayload, result);
        } else if ("pullrequest:created".equals(event) || "pullrequest:updated".equals(event)) {
            return handlePullRequestEvent(jsonPayload, result);
        } else if ("pullrequest:comment_created".equals(event)) {
            return handlePullRequestCommentEvent(jsonPayload, result);
        } else {
            log.error("Unsupported Bitbucket event: {}", event);
            result.setValid(false);
        }

        return result;
    }

    private WebhookResult handlePushEvent(String jsonPayload, WebhookResult result) {
        List<WebhookResult> results = handlePushEventResults(jsonPayload, result);
        if (!results.isEmpty()) {
            WebhookResult preferredPush = results.stream()
                    .filter(r -> "push".equals(r.getEvent()))
                    .findFirst()
                    .orElse(null);
            if (preferredPush != null) {
                results.stream()
                        .map(WebhookResult::getTag)
                        .filter(tag -> tag != null && !tag.isBlank())
                        .findFirst()
                        .ifPresent(preferredPush::setTag);
                return preferredPush;
            }
            return results.getFirst();
        }
        result.setBranch("");
        result.setValid(false);
        return result;
    }

    private List<WebhookResult> handlePushEventResults(String jsonPayload, WebhookResult template) {
        List<WebhookResult> results = new ArrayList<>();
        try {
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            JsonNode changesArray = rootNode.path("push").path("changes");
            if (!changesArray.isArray() || changesArray.isEmpty()) {
                log.error("Bitbucket push event contains no changes");
                return results;
            }

            for (JsonNode change : changesArray) {
                String changeType = change.path("new").path("type").asText("");
                String targetType = change.path("new").path("target").path("type").asText("");
                if ("branch".equals(changeType) && "commit".equals(targetType)) {
                    WebhookResult branchResult = template.copy();
                    branchResult.setEvent("push");
                    results.add(handlePushCommit(rootNode, branchResult, change));
                } else if ("tag".equals(changeType)) {
                    WebhookResult tagResult = template.copy();
                    results.add(handleTagCreationEvent(change, tagResult));
                } else if (changeType.isEmpty()) {
                    String oldName = change.path("old").path("name").asText("");
                    log.debug("Ignoring Bitbucket delete-only push change for {}", oldName);
                } else {
                    log.warn("Unsupported Bitbucket push change type: {}", changeType);
                }
            }
        } catch (Exception e) {
            log.error("Error parsing push event JSON response", e);
        }

        return results;
    }

    private WebhookResult handlePushCommit(JsonNode rootNode, WebhookResult result, JsonNode changesNode) {
        String ref = changesNode.path("new").path("name").asText("");
        result.setBranch(ref);

        JsonNode targetNode = changesNode.path("new").path("target");
        result.setCreatedBy(extractAuthorEmail(targetNode, "Unknown"));

        String commit = targetNode.path("hash").asText("");
        if (!commit.isBlank()) {
            log.info("Bitbucket commit: {}", commit);
            result.setCommit(commit);
        }

        String diffUrl = resolvePushDiffUrl(rootNode, changesNode, commit);
        if (diffUrl != null) {
            log.info("Bitbucket diff file: {}", diffUrl);
            result.setPrFilesUrl(diffUrl);
            if (result.getWorkspaceId() != null && !result.getWorkspaceId().isBlank()) {
                result.setFileChanges(getFileChanges(diffUrl, result.getWorkspaceId()));
            }
        }

        return result;
    }

    private String resolvePushDiffUrl(JsonNode rootNode, JsonNode changesNode, String commit) {
        String changeDiff = changesNode.path("links").path("diff").path("href").asText("");
        if (!changeDiff.isBlank()) {
            return changeDiff;
        }
        // Fallback for new-branch pushes when Bitbucket omits links.diff; note /diff/{hash}
        // diffs the tip commit against its first parent, so multi-commit new-branch pushes
        // only inspect files from the tip commit.
        if (commit != null && !commit.isBlank()) {
            String repoSelfHref = rootNode.path("repository").path("links").path("self").path("href").asText("");
            if (!repoSelfHref.isBlank()) {
                return repoSelfHref.replaceAll("/+$", "") + "/diff/" + commit;
            }
        }
        return null;
    }

    private String extractAuthorEmail(JsonNode targetNode, String defaultValue) {
        JsonNode authorNode = targetNode.path("author");
        if (!authorNode.has("raw")) {
            return defaultValue;
        }
        String author = authorNode.path("raw").asText("");
        int start = author.indexOf("<");
        int end = author.indexOf(">", start + 1);
        if (start >= 0 && end > start) {
            return author.substring(start + 1, end);
        }
        return author.isBlank() ? defaultValue : author;
    }

    private WebhookResult handlePullRequestEvent(String jsonPayload, WebhookResult result) {
        result.setEvent("pull_request");
        try {
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            JsonNode pullRequestNode = rootNode.path("pullrequest");

            result.setPrNumber(pullRequestNode.path("id").asInt());

            String sourceBranch = pullRequestNode.path("source").path("branch").path("name").asText();
            result.setBranch(sourceBranch);
            String destinationBranch = pullRequestNode.path("destination").path("branch").path("name").asText(null);
            result.setBaseBranch(destinationBranch);

            result.setCreatedBy("no-reply@terrakube.io");

            String commit = pullRequestNode.path("source").path("commit").path("hash").asText();
            result.setCommit(commit);

            JsonNode linksNode = pullRequestNode.path("links");
            if (linksNode.has("diff")) {
                String diffUrl = linksNode.path("diff").path("href").asText();
                result.setPrFilesUrl(diffUrl);
                if (result.getWorkspaceId() != null && !result.getWorkspaceId().isBlank()) {
                    result.setFileChanges(getFileChanges(diffUrl, result.getWorkspaceId()));
                }
            }
            
            log.info("Bitbucket pull request event processed for branch: {}", sourceBranch);
        } catch (Exception e) {
            log.error("Error parsing pull request event JSON response", e);
            result.setBranch("");
        }

        return result;
    }

    private WebhookResult handleTagCreationEvent(JsonNode changesNode, WebhookResult result) {
        result.setEvent("release");
        try {
            JsonNode newNode = changesNode.path("new");

            String tagName = newNode.path("name").asText();
            result.setBranch(tagName);
            result.setTag(tagName);
            result.setRelease(true);

            JsonNode targetNode = newNode.path("target");
            if (targetNode.has("hash")) {
                String commit = targetNode.path("hash").asText();
                result.setCommit(commit);
            }

            result.setCreatedBy(extractAuthorEmail(targetNode, "Unknown"));
            result.setValid(true);

            log.info("Bitbucket tag creation event processed for tag: {}", tagName);
        } catch (Exception e) {
            log.error("Error parsing tag creation event JSON response", e);
            result.setBranch("");
        }
        return result;
    }

    private WebhookResult handlePullRequestCommentEvent(String jsonPayload, WebhookResult result) {
        result.setEvent("issue_comment");
        try {
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            String commentBody = rootNode.path(PATH_COMMENT).path("content").path("raw").asText().trim();
            String command = parseTerrakubeCommand(commentBody);

            if (command == null) {
                result.setValid(false);
                return result;
            }

            result.setPrComment(true);
            result.setCommentBody(commentBody);
            result.setCommentCommand(command);
            result.setCommentId(rootNode.path(PATH_COMMENT).path("id").asText());
            result.setCreatedBy(rootNode.path(PATH_COMMENT).path("user").path("display_name").asText());
            result.setCommentAuthorId(rootNode.path(PATH_COMMENT).path("user").path("uuid").asText(""));

            JsonNode pullRequestNode = rootNode.path("pullrequest");
            result.setPrNumber(pullRequestNode.path("id").asInt());
            result.setBranch(pullRequestNode.path("source").path("branch").path("name").asText());
            result.setBaseBranch(pullRequestNode.path("destination").path("branch").path("name").asText(null));
            result.setCommit(pullRequestNode.path("source").path("commit").path("hash").asText());

            JsonNode linksNode = pullRequestNode.path("links");
            if (linksNode.has("diff")) {
                String diffUrl = linksNode.path("diff").path("href").asText();
                result.setPrFilesUrl(diffUrl);
                if (result.getWorkspaceId() != null && !result.getWorkspaceId().isBlank()) {
                    result.setFileChanges(getFileChanges(diffUrl, result.getWorkspaceId()));
                }
            }

            log.info("Bitbucket PR comment event processed for PR #{}", pullRequestNode.path("id").asInt());
        } catch (Exception e) {
            log.error("Error parsing pull request comment event JSON response", e);
            result.setValid(false);
        }
        return result;
    }

    public String postPrComment(Job job, String markdownBody) {
        Workspace workspace = job.getWorkspace();
        String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
        String apiUrl = workspace.getVcs().getApiUrl() + "/repositories/" + String.join("/", ownerAndRepo)
                + "/pullrequests/" + job.getPrNumber() + "/comments";

        String escapedBody = escapeJsonString(markdownBody);
        String body = "{\"content\":{\"raw\":\"" + escapedBody + "\"}}";

        ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(workspace.getVcs()), body, apiUrl, HttpMethod.POST);
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            try {
                JsonNode node = objectMapper.readTree(response.getBody());
                String commentId = node.path("id").asText();
                log.info("PR comment posted successfully on PR #{} in workspace {}", job.getPrNumber(), workspace.getName());
                return commentId;
            } catch (Exception e) {
                log.error("Error parsing PR comment response", e);
            }
        } else {
            log.error("Failed to post PR comment on PR #{} in workspace {}", job.getPrNumber(), workspace.getName());
        }
        return null;
    }

    public boolean updatePrComment(Job job, String commentId, String markdownBody) {
        Workspace workspace = job.getWorkspace();
        String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
        String apiUrl = workspace.getVcs().getApiUrl() + "/repositories/" + String.join("/", ownerAndRepo)
                + "/pullrequests/" + job.getPrNumber() + "/comments/" + commentId;

        String escapedBody = escapeJsonString(markdownBody);
        String body = "{\"content\":{\"raw\":\"" + escapedBody + "\"}}";

        ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(workspace.getVcs()), body, apiUrl, HttpMethod.PUT);
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            log.info("PR comment {} updated successfully on PR #{} in workspace {}", commentId, job.getPrNumber(), workspace.getName());
            return true;
        }
        log.error("Failed to update PR comment {} on PR #{} in workspace {}", commentId, job.getPrNumber(), workspace.getName());
        return false;
    }

    /**
     * The effective permission of a user on the workspace's repository, from Bitbucket Cloud's
     * {@code GET /workspaces/{workspace}/permissions/repositories/{repo_slug}}: "admin", "write" or "read",
     * the highest the user has directly, through a group or through the project, and "none" when
     * Bitbucket lists no permission for the user. The endpoint needs a connection with admin permission
     * on the repository, as creating its webhook does. Empty when Bitbucket could not be asked, so a
     * caller that gates on it can refuse.
     */
    public Optional<String> getRepositoryPermission(Workspace workspace, String userUuid) {
        if (userUuid == null || !BITBUCKET_USER_UUID.matcher(userUuid).matches()) {
            log.warn("Not a Bitbucket user uuid, permission not checked: {}", userUuid);
            return Optional.empty();
        }
        try {
            String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
            String query = URLEncoder.encode("user.uuid=\"" + userUuid + "\"", StandardCharsets.UTF_8);
            // 100 is the largest page: should Bitbucket ignore the filter, the user is still on the first page
            // of a repository with up to 100 members.
            String apiUrl = workspace.getVcs().getApiUrl() + "/workspaces/" + ownerAndRepo[0]
                    + "/permissions/repositories/" + ownerAndRepo[1] + "?q=" + query + "&pagelen=100";
            ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(workspace.getVcs()), null, apiUrl,
                    HttpMethod.GET);
            if (response == null || !response.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read the permission of user {} on workspace {}", userUuid, workspace.getName());
                return Optional.empty();
            }
            JsonNode page = objectMapper.readTree(response.getBody());
            JsonNode values = page.path("values");
            if (!values.isArray()) {
                log.error("Could not read the permission of user {} on workspace {}: the response has no values list",
                        userUuid, workspace.getName());
                return Optional.empty();
            }
            for (JsonNode entry : values) {
                if (userUuid.equalsIgnoreCase(entry.path("user").path("uuid").asText(""))) {
                    String permission = entry.path("permission").asText("");
                    return permission.isEmpty() ? Optional.empty() : Optional.of(permission);
                }
            }
            if (page.hasNonNull("next")) {
                // The filter was not applied and the user may be on a later page: "none" could be wrong.
                log.error("Could not read the permission of user {} on workspace {}: Bitbucket did not filter by user",
                        userUuid, workspace.getName());
                return Optional.empty();
            }
            return Optional.of("none");
        } catch (HttpClientErrorException.Forbidden e) {
            log.error("Could not read the permission of user {} on workspace {}: Bitbucket answered 403, the VCS "
                    + "connection needs admin permission on the repository", userUuid, workspace.getName());
            return Optional.empty();
        } catch (Exception e) {
            log.error("Could not read the permission of user {} on workspace {}: {}", userUuid, workspace.getName(),
                    e.getMessage());
            return Optional.empty();
        }
    }

    private record DiffFetchResult(String body, String redirectLocation) {
    }

    private List<String> getFileChanges(String diffFile, String workspaceId) {
        if (diffFile == null || diffFile.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            return new ArrayList<>();
        }

        try {
            Workspace workspace = workspaceRepository.findById(UUID.fromString(workspaceId)).orElse(null);
            if (workspace == null || workspace.getVcs() == null) {
                log.warn("Workspace {} or its VCS is missing, cannot fetch Bitbucket diff", workspaceId);
                return new ArrayList<>();
            }
            return fetchDiffFileChanges(workspace.getVcs(), diffFile);
        } catch (Exception e) {
            log.error(e.getMessage());
            return new ArrayList<>();
        }
    }

    public List<String> fetchDiffFileChanges(Vcs vcs, String diffFile) {
        List<String> fileChanges = new ArrayList<>();
        if (vcs == null || diffFile == null || diffFile.isBlank()) {
            return fileChanges;
        }

        try {
            if (!VcsApiUrlValidator.isAllowedForVcs(vcs, diffFile)) {
                log.warn("Blocked Bitbucket diff request to URL outside configured VCS API origin");
                return fileChanges;
            }

            String accessToken = "Bearer " + tokens.accessToken(vcs);
            WebClient webClient = webClientBuilder
                    .clone()
                    .uriBuilderFactory(createNoEncodingUriBuilderFactory())
                    .clientConnector(webClientConnector)
                    .defaultHeader(HttpHeaders.AUTHORIZATION, accessToken)
                    .build();

            String diffContent = fetchDiffFollowingSameOriginRedirects(webClient, vcs, diffFile);
            if (diffContent == null) {
                return fileChanges;
            }

            new BufferedReader(new StringReader(diffContent)).lines().forEach(line -> {
                if (line.startsWith("diff --git ")) {
                    log.warn("Checking change: {}", line);
                    // Example
                    // diff --git a/work1/main.tf b/work1/main.tf
                    String file = line.split("\\s+")[2].substring(2);
                    log.warn("Adding file: {}", file);
                    fileChanges.add(file);
                }
            });
        } catch (Exception e) {
            log.error(e.getMessage());
        }

        return fileChanges;
    }

    private String fetchDiffFollowingSameOriginRedirects(WebClient webClient, Vcs vcs, String initialUrl) {
        Instant deadline = Instant.now().plus(DIFF_FETCH_TIMEOUT);
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= MAX_DIFF_REDIRECTS; hop++) {
            Duration remaining = Duration.between(Instant.now(), deadline);
            if (remaining.isZero() || remaining.isNegative()) {
                log.warn("Timed out fetching Bitbucket diff");
                return null;
            }
            if (!VcsApiUrlValidator.isAllowedForVcs(vcs, currentUrl)) {
                log.warn("Blocked Bitbucket diff request to URL outside configured VCS API origin");
                return null;
            }
            log.info("Bitbucket diff: {}", currentUrl);
            DiffFetchResult result = webClient.get()
                    .uri(currentUrl)
                    .exchangeToMono(response -> {
                        if (response.statusCode().is3xxRedirection()) {
                            String location = response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION);
                            return response.releaseBody().thenReturn(new DiffFetchResult(null, location));
                        }
                        if (response.statusCode().is2xxSuccessful()) {
                            return response.bodyToMono(String.class)
                                    .defaultIfEmpty("")
                                    .map(body -> new DiffFetchResult(body, null));
                        }
                        log.error("Failed to fetch Bitbucket diff, HTTP {}", response.statusCode());
                        return response.releaseBody().then(Mono.empty());
                    })
                    .timeout(remaining)
                    .block();

            if (result == null) {
                return null;
            }
            if (result.redirectLocation() == null) {
                return result.body();
            }
            String resolvedLocation;
            try {
                resolvedLocation = URI.create(currentUrl).resolve(result.redirectLocation().trim()).toString();
            } catch (IllegalArgumentException _) {
                log.warn("Blocked Bitbucket diff redirect with invalid Location header");
                return null;
            }
            currentUrl = resolvedLocation;
        }
        log.warn("Exceeded maximum redirect hops fetching Bitbucket diff");
        return null;
    }

    private DefaultUriBuilderFactory createNoEncodingUriBuilderFactory() {
        DefaultUriBuilderFactory factory = new DefaultUriBuilderFactory();
        factory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.NONE);
        return factory;
    }


    public String createOrUpdateWebhook(Workspace workspace, Webhook webhook) {
        String remoteHookId = webhook.getRemoteHookId();
        if (remoteHookId == null || remoteHookId.isEmpty()) {
            String secret = Base64.getEncoder()
                    .encodeToString(workspace.getId().toString().getBytes(StandardCharsets.UTF_8));
            String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
            String webhookUrl = String.format("%s/webhook/v1/%s", webhookBaseUrl, webhook.getId().toString());

            // Check if any event has PR workflow enabled
            boolean hasPrWorkflow = webhook.getEvents() != null && webhook.getEvents().stream()
                    .anyMatch(e -> e.isPrWorkflowEnabled());
            String commentEvent = hasPrWorkflow ? ",\"pullrequest:comment_created\"" : "";

            // Create the body with support for push, pull request, and release events
            String body = "{\"description\":\"Terrakube\",\"url\":\"" + webhookUrl
                    + "\",\"active\":true,\"events\":[\"repo:push\",\"pullrequest:created\",\"pullrequest:updated\"" + commentEvent + "],\"secret\":\"" + secret + "\"}";

            String apiUrl = workspace.getVcs().getApiUrl() + "/repositories/" + String.join("/", ownerAndRepo) + "/hooks";

            ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(workspace.getVcs()), body, apiUrl,
                    HttpMethod.POST);

            // Extract the id from the response
            if (response.getStatusCode().value() == 201) {
                try {
                    JsonNode rootNode = objectMapper.readTree(response.getBody());
                    remoteHookId = rootNode.path("uuid").asText();
                } catch (Exception e) {
                    log.error("Error parsing JSON response", e);
                }

                log.info("Bitbucket Hook created successfully for workspace {}/{} with id {}",
                        workspace.getOrganization().getName(), workspace.getName(), remoteHookId);
            } else {
                log.error("Error creating the webhook" + response.getBody());
            }
        } else {
            log.info("webhook already created. Updating webhook with remote hook id {}", remoteHookId);
        }


        return remoteHookId;
    }

    public boolean deleteWebhook(Workspace workspace, String webhookRemoteId) {
        String apiUrl = webhookRemoteId;
        String ownerAndRepo = String.join("/", extractOwnerAndRepo(workspace.getSource()));

        if (!webhookRemoteId.substring(0, 4).equals("http")) {
            apiUrl = workspace.getVcs().getApiUrl() + "/repositories/" + ownerAndRepo + "/hooks/" + webhookRemoteId;
        } else if (!VcsApiUrlValidator.isAllowedForVcs(workspace.getVcs(), apiUrl)) {
            log.warn("Blocked Bitbucket webhook deletion to URL outside configured VCS API origin");
            return false;
        }

        ResponseEntity<String> response;
        try {
            response = callBitBucketApi(tokens.accessToken(workspace.getVcs()), "", apiUrl, HttpMethod.DELETE);
        } catch (HttpClientErrorException.NotFound _) {
            log.info("Webhook {} on repository {} no longer exists on Bitbucket", webhookRemoteId, ownerAndRepo);
            return true;
        }
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            log.info("Webhook with remote hook id {} on repository {} deleted successfully", webhookRemoteId,
                    ownerAndRepo);
            return true;
        }
        log.warn("Failed to delete webhook with remote hook id {} on repository {}, message {}", webhookRemoteId,
                ownerAndRepo, response != null ? response.getBody() : "no response");
        return false;
    }

    /**
     * Creates or updates the single shared Bitbucket webhook for a repository, mirroring
     * {@code GitHubWebhookService#createOrUpdateRepoWebhook}.
     */
    public String createOrUpdateRepoWebhook(RepoWebhook repoWebhook, Set<WebhookEventType> eventTypes,
            boolean hasPrWorkflow, boolean tagEvents) {
        String remoteHookId = repoWebhook.getRemoteHookId();
        Vcs vcs = repoWebhook.getVcs();
        String[] ownerAndRepo = extractOwnerAndRepo(repoWebhook.getRepositoryUrl());
        String webhookUrl = String.format("%s/webhook/v2/%s", webhookBaseUrl, repoWebhook.getId().toString());

        Set<String> eventNames = new LinkedHashSet<>();
        if (eventTypes.contains(WebhookEventType.PUSH) || eventTypes.contains(WebhookEventType.RELEASE) || tagEvents) {
            eventNames.add("repo:push");
        }
        if (eventTypes.contains(WebhookEventType.PULL_REQUEST)) {
            eventNames.add("pullrequest:created");
            eventNames.add("pullrequest:updated");
        }
        if (hasPrWorkflow) {
            eventNames.add("pullrequest:comment_created");
        }

        String eventsJson = eventNames.stream().map(e -> "\"" + e + "\"").collect(Collectors.joining(","));
        String body = "{\"description\":\"Terrakube\",\"url\":\"" + webhookUrl
                + "\",\"active\":true,\"events\":[" + eventsJson
                + "],\"secret\":\"" + repoWebhook.getWebhookSecret() + "\"}";

        String hooksUrl = vcs.getApiUrl() + "/repositories/" + String.join("/", ownerAndRepo) + "/hooks";

        if (remoteHookId != null && !remoteHookId.isEmpty()) {
            String updateUrl = remoteHookId.startsWith("http") ? remoteHookId : hooksUrl + "/" + remoteHookId;
            if (remoteHookId.startsWith("http") && !VcsApiUrlValidator.isAllowedForVcs(vcs, updateUrl)) {
                throw new IllegalStateException("Blocked Bitbucket webhook update to URL outside configured VCS API origin");
            }
            try {
                callBitBucketApi(tokens.accessToken(vcs), body, updateUrl, HttpMethod.PUT);
                log.info("Bitbucket repo webhook {} updated", remoteHookId);
                return remoteHookId;
            } catch (HttpClientErrorException.NotFound _) {
                log.warn("Bitbucket repo webhook {} of {} no longer exists, creating it again",
                        remoteHookId, repoWebhook.getRepositoryUrl());
                remoteHookId = null;
            }
        }

        ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(vcs), body, hooksUrl, HttpMethod.POST);
        if (response != null && (response.getStatusCode().value() == 201 || response.getStatusCode().value() == 200)) {
            try {
                remoteHookId = objectMapper.readTree(response.getBody()).path("uuid").asText();
            } catch (Exception e) {
                log.error("Error parsing JSON response", e);
            }
            log.info("Bitbucket repo webhook created successfully with id {}", remoteHookId);
        }
        if (remoteHookId == null || remoteHookId.isBlank()) {
            throw new IllegalStateException("The Bitbucket repository webhook of " + repoWebhook.getRepositoryUrl()
                    + " was not created (" + (response == null ? "no response" : "no id returned") + ")");
        }

        return remoteHookId;
    }

    /**
     * Deletes the shared Bitbucket webhook of an orphaned repository.
     */
    public void deleteRepoWebhook(RepoWebhook repoWebhook) {
        String remoteHookId = repoWebhook.getRemoteHookId();
        if (remoteHookId == null || remoteHookId.isEmpty()) {
            log.warn("No remote hook id found for repo webhook {}, skipping deletion", repoWebhook.getId());
            return;
        }
        Vcs vcs = repoWebhook.getVcs();
        String ownerAndRepo = String.join("/", extractOwnerAndRepo(repoWebhook.getRepositoryUrl()));
        String apiUrl = remoteHookId.startsWith("http")
                ? remoteHookId
                : vcs.getApiUrl() + "/repositories/" + ownerAndRepo + "/hooks/" + remoteHookId;
        if (remoteHookId.startsWith("http") && !VcsApiUrlValidator.isAllowedForVcs(vcs, apiUrl)) {
            log.warn("Blocked Bitbucket repo webhook deletion to URL outside configured VCS API origin");
            return;
        }

        ResponseEntity<String> response = callBitBucketApi(tokens.accessToken(vcs), "", apiUrl, HttpMethod.DELETE);
        if (response != null && response.getStatusCode().value() == 204) {
            log.info("Repo webhook with remote hook id {} on repository {} deleted successfully", remoteHookId,
                    ownerAndRepo);
        } else {
            log.warn("Failed to delete repo webhook with remote hook id {} on repository {}, message {}", remoteHookId,
                    ownerAndRepo, response != null ? response.getBody() : "no response");
        }
    }

    private ResponseEntity<String> callBitBucketApi(String token, String body, String apiUrl, HttpMethod httpMethod) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/json");
        headers.set("Authorization", "Bearer " + token);

        // Bitbucket webhook UUIDs contain '{...}', which RestTemplate's String overload interprets as URI template variables.
        URI encodedUri = URI.create(apiUrl.replace("{", "%7B").replace("}", "%7D"));
        return makeApiRequest(headers, body, encodedUri, httpMethod);
    }
}