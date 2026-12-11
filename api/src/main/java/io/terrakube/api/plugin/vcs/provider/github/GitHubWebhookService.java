package io.terrakube.api.plugin.vcs.provider.github;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.stereotype.Service;
import io.terrakube.api.plugin.vcs.PullRequestApproval;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.plugin.vcs.WebhookServiceBase;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class GitHubWebhookService extends WebhookServiceBase {

    private static final String PATH_COMMENT = "comment";
    private static final String REF_TAGS_PREFIX = "refs/tags/";

    private final ObjectMapper objectMapper;
    private final TokenService tokenService;

    @Value("#{@publicUrls.webhookBaseUrl()}")
    private String apiBaseUrl;
    @Value("#{@publicUrls.hasWebhookBaseUrlOverride()}")
    private boolean reconcileWebhookUrl;
    @Value("${io.terrakube.ui.url}")
    private String uiUrl;
    @Value("${io.terrakube.webhook.insecure-ssl:1}")
    private String insecureSsl;

    public GitHubWebhookService(ObjectMapper objectMapper, TokenService tokenService) {
        this.objectMapper = objectMapper;
        this.tokenService = tokenService;
    }

    public WebhookResult processWebhook(String jsonPayload, Map<String, String> headers, String token, Vcs vcs,
            String workspaceSource) {
        return handleWebhook(jsonPayload, headers, token, "x-hub-signature-256", JobVia.GITHUB.getValue(),
                (payload, result, headerMap) -> handleEvent(payload, result, headerMap, vcs, workspaceSource));
    }

    private WebhookResult handleEvent(String jsonPayload, WebhookResult result, Map<String, String> headers, Vcs vcs,
            String workspaceSource) {
        String event = headers.get("x-github-event");
        result.setEvent(event);
        if (event.equals("ping")) {
            return result;
        }

        JsonNode rootNode = null;
        try {
            rootNode = objectMapper.readTree(jsonPayload);
        } catch (Exception e) {
            log.error("Error parsing JSON response", e);
        }

        if (rootNode == null) {
            log.error("Error fetching root node from JSON payload");
            return result;
        }

        // Handle push event
        if ("push".equals(event)) {
            // Extract branch from the ref. A tag push keeps its tag name as the branch too: workspaces have
            // always matched tag pushes that way.
            String rawRef = rootNode.path("ref").asText();
            String[] ref = rawRef.split("/");
            String[] extractedBranch = Arrays.copyOfRange(ref, 2, ref.length);
            result.setBranch(String.join("/", extractedBranch));
            if (rawRef.startsWith(REF_TAGS_PREFIX)) {
                result.setTag(rawRef.substring(REF_TAGS_PREFIX.length()));
            }

            // Extract the user who triggered the webhook
            String pusher = rootNode.path("sender").path("login").asText("");
            if (pusher.isBlank()) {
                pusher = rootNode.path("pusher").path("name").asText("");
            }
            result.setCreatedBy(pusher);

            // Extract files changed in the push
            List<String> fileChanges = new ArrayList<>();
            try {
                GitHubWebhookModel gitHubWebhookModel = objectMapper.readValue(jsonPayload, GitHubWebhookModel.class);
                result.setCommit(gitHubWebhookModel.getHead_commit().getId());
                gitHubWebhookModel.getCommits().forEach(commit -> {
                    fileChanges.addAll(commit.getAdded());
                    fileChanges.addAll(commit.getRemoved());
                    fileChanges.addAll(commit.getModified());
                });
                result.setFileChanges(fileChanges);

            } catch (Exception e) {
                log.error("Error parsing JSON response", e);
            }
            // Handle pull request event (opened, synchronize, reopened)
        } else if ("pull_request".equals(event)) {
            String action = rootNode.path("action").asText();
            if ("opened".equals(action) || "synchronize".equals(action) || "reopened".equals(action)) {
                int prNumber = rootNode.path("number").asInt();
                result.setPrNumber(prNumber);

                String prCommitId = rootNode.path("pull_request").path("head").path("sha").asText();
                result.setCommit(prCommitId);

                String prBranch = rootNode.path("pull_request").path("head").path("ref").asText();
                result.setBranch(prBranch);
                String prBaseBranch = rootNode.path("pull_request").path("base").path("ref").asText(null);
                result.setBaseBranch(prBaseBranch);

                // Set createdBy to the user who created the PR
                String prUser = rootNode.path("pull_request").path("user").path("login").asText();
                result.setCreatedBy(prUser);
                
                if (vcs != null) {
                    String[] ownerAndRepo = resolveOwnerAndRepo(workspaceSource);
                    String prFilesUrl = buildPrUrl(vcs, ownerAndRepo, prNumber);
                    if (ownerAndRepo != null && prNumber > 0 && prFilesUrl != null) {
                        prFilesUrl = prFilesUrl + "/files";
                        result.setPrFilesUrl(prFilesUrl);
                        result.setFileChanges(getPrFileChanges(vcs, ownerAndRepo, prFilesUrl));
                    } else {
                        result.setValid(false);
                    }
                } else {
                    String prFilesUrl = rootNode.path("pull_request").path("url").asText() + "/files";
                    result.setPrFilesUrl(prFilesUrl);
                }
            } else {
                result.setValid(false);
                log.info("Ignoring pull_request with action '{}': only 'opened', 'synchronize' and 'reopened' are handled", action);
            }
        } else if ("release".equals(event)) {
            String action = rootNode.path("action").asText();
            if ("created".equals(action)){
                log.info("Received release created webhook event for repository {}", rootNode.path("repository").path("full_name"));
                result.setValid(true);
                result.setRelease(true);
                result.setBranch(rootNode.path("release").path("tag_name").asText());
                result.setTag(rootNode.path("release").path("tag_name").asText());
            } else {
                result.setValid(false);
                log.info("Ignoring release with action '{}': only 'created' is handled", action);
            }
        } else if ("create".equals(event)) {
            // Sent for new branches and tags. Only tags matter, and only to modules.
            if ("tag".equals(rootNode.path("ref_type").asText())) {
                result.setTag(rootNode.path("ref").asText());
                result.setCreatedBy(rootNode.path("sender").path("login").asText(""));
            } else {
                result.setValid(false);
                log.info("Ignoring github create event for a {}", rootNode.path("ref_type").asText());
            }
        } else if ("issue_comment".equals(event)) {
            String action = rootNode.path("action").asText();
            if ("created".equals(action)) {
                JsonNode issueNode = rootNode.path("issue");
                // Only process comments on pull requests
                if (issueNode.has("pull_request")) {
                    String commentBody = rootNode.path(PATH_COMMENT).path("body").asText().trim();
                    String command = parseTerrakubeCommand(commentBody);
                    if (command != null) {
                        result.setPrComment(true);
                        result.setCommentBody(commentBody);
                        result.setCommentCommand(command);
                        result.setCommentId(rootNode.path(PATH_COMMENT).path("id").asText());
                        result.setPrNumber(issueNode.path("number").asInt());
                        result.setCreatedBy(rootNode.path(PATH_COMMENT).path("user").path("login").asText());

                        // Fetch PR details to get head SHA and branch
                        int prNumber = issueNode.path("number").asInt();

                        if (vcs != null) {
                            String[] ownerAndRepo = resolveOwnerAndRepo(workspaceSource);
                            String prUrl = buildPrUrl(vcs, ownerAndRepo, prNumber);
                            if (ownerAndRepo == null || prNumber <= 0 || prUrl == null) {
                                result.setValid(false);
                                return result;
                            }

                            ResponseEntity<String> prResponse = callGitHubApi(vcs, ownerAndRepo, null, prUrl, HttpMethod.GET);
                            if (prResponse != null && prResponse.getStatusCode().is2xxSuccessful()) {
                                try {
                                    JsonNode prNode = objectMapper.readTree(prResponse.getBody());
                                    result.setCommit(prNode.path("head").path("sha").asText());
                                    result.setBranch(prNode.path("head").path("ref").asText());
                                    result.setBaseBranch(prNode.path("base").path("ref").asText(null));

                                    String prFilesUrl = prUrl + "/files";
                                    result.setFileChanges(getPrFileChanges(vcs, ownerAndRepo, prFilesUrl));
                                } catch (Exception e) {
                                    log.error("Error fetching PR details for issue_comment", e);
                                    result.setValid(false);
                                }
                            } else {
                                log.error("Failed to fetch PR details for issue_comment");
                                result.setValid(false);
                            }
                        } else {
                            // No Vcs yet on the shared (v2) path - defer to resolvePrDetails.
                            String prUrl = issueNode.path("pull_request").path("url").asText();
                            result.setPrDetailsUrl(prUrl);
                            result.setPrFilesUrl(prUrl + "/files");
                        }
                    } else {
                        log.info("Ignoring issue_comment on PR: no terrakube command found in comment body");
                        result.setValid(false);
                    }
                } else {
                    result.setValid(false);
                }
            } else {
                log.info("Ignoring issue_comment with action '{}': only 'created' is handled", action);
                result.setValid(false);
            }
        } else {
            result.setValid(false);
            log.info("Ignoring GitHub event '{}': only 'push', 'pull_request', 'release' and 'issue_comment' are handled", result.getEvent());
        }

        return result;
    }

    private String[] resolveOwnerAndRepo(String workspaceSource) {
        if (workspaceSource == null || workspaceSource.isBlank()) {
            log.warn("Blocked GitHub API request: workspace source URL is missing");
            return null;
        }
        return extractOwnerAndRepo(workspaceSource);
    }

    private String buildPrUrl(Vcs vcs, String[] ownerAndRepo, int prNumber) {
        if (vcs == null || vcs.getApiUrl() == null || vcs.getApiUrl().isBlank()
                || ownerAndRepo == null || ownerAndRepo.length < 2
                || ownerAndRepo[0] == null || ownerAndRepo[0].isBlank()
                || ownerAndRepo[1] == null || ownerAndRepo[1].isBlank()
                || prNumber <= 0) {
            return null;
        }
        String baseApiUrl = vcs.getApiUrl().trim();
        while (baseApiUrl.endsWith("/")) {
            baseApiUrl = baseApiUrl.substring(0, baseApiUrl.length() - 1);
        }
        return baseApiUrl + "/repos/" + ownerAndRepo[0] + "/" + ownerAndRepo[1] + "/pulls/" + prNumber;
    }

    private boolean isExpectedRepoPath(Vcs vcs, String[] ownerAndRepo, String candidateUrl) {
        if (vcs == null || vcs.getApiUrl() == null || ownerAndRepo == null || ownerAndRepo.length < 2
                || candidateUrl == null || candidateUrl.isBlank()) {
            return false;
        }
        try {
            URI baseUri = URI.create(vcs.getApiUrl().trim()).normalize();
            URI candidateUri = URI.create(candidateUrl.trim()).normalize();
            String basePath = baseUri.getRawPath();
            if (basePath == null || "/".equals(basePath)) {
                basePath = "";
            }
            while (basePath.endsWith("/")) {
                basePath = basePath.substring(0, basePath.length() - 1);
            }
            String expectedPrefix = (basePath + "/repos/" + ownerAndRepo[0] + "/" + ownerAndRepo[1] + "/")
                    .toLowerCase(Locale.ROOT);
            String candidatePath = candidateUri.getRawPath();
            return candidatePath != null && candidatePath.toLowerCase(Locale.ROOT).startsWith(expectedPrefix);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    public void sendCommitStatus(Job job, String customContext, GithubCommitStatus commitStatus, String description) {
        Workspace workspace = job.getWorkspace();
        String jobUrl = String.format("%s/organizations/%s/workspaces/%s/runs/%s", uiUrl,
                workspace.getOrganization().getId(), workspace.getId(), job.getId());
        String[] ownerAndRepos = extractOwnerAndRepo(workspace.getSource());

        String apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepos) + "/statuses/"
                + job.getCommitId();

        log.info(String.format("Sending commit status %s (context: %s) to GitHub for commit %s", commitStatus, customContext, job.getCommitId()));

        String safeDescription = description != null && description.length() > 140 ? description.substring(0, 140) : (description != null ? description : "");
        String body = "{\"state\":\"" + commitStatus.name()
                + "\",\"description\":\"" + safeDescription + "\",\"target_url\":\""
                + jobUrl + "\",\"context\":\"" + customContext + "\"}";

        ResponseEntity<String> response = callGitHubApi(workspace.getVcs(), ownerAndRepos, body, apiUrl,
                HttpMethod.POST);

        if (response == null) {
            log.error("Failed to send commit status on workspace {} in organization {} to GitHub", workspace.getName(),
                    workspace.getOrganization().getName());
            return;
        }

        if (response.getStatusCode().value() == 201) {
            log.info("Commit status sent successfully to GitHub");
        } else {
            log.error(String.format("Failed to send commit status to GitHub, message %s", response.getBody()));
        }
    }

    public void sendCommitStatus(Job job, JobStatus jobStatus, String runSummary) {
        Workspace workspace = job.getWorkspace();
        String commitStatusContext = "Terrakube - " + workspace.getOrganization().getName() + " - "
                + workspace.getName();

        GithubCommitStatus commitStatus = GithubCommitStatus.pending;
        switch (jobStatus) {
            case completed:
                commitStatus = GithubCommitStatus.success;
                break;
            case failed:
            case rejected:
            case cancelled:
                commitStatus = GithubCommitStatus.failure;
                break;
            case unknown:
                commitStatus = GithubCommitStatus.error;
                break;
            default:
                break;
        }
        String commitStatusDescription = buildCommitStatusDescription(jobStatus, runSummary);
        sendCommitStatus(job, commitStatusContext, commitStatus, commitStatusDescription);
    }

    // GitHub's commit-status description has a hard 140-character API limit.
    public static String buildCommitStatusDescription(JobStatus jobStatus, String runSummary) {
        String description = WebhookServiceBase.buildCommitStatusDescription(jobStatus, runSummary);
        return description.length() > 140 ? description.substring(0, 140) : description;
    }

    // GitHub paginates /pulls/{number}/files at 30 entries per page by default (100 max per page,
    // up to 3000 files total across pages) - a single unpaginated request silently truncates the
    // file list for any PR touching more files than fit on one page, which is common for monorepo
    // PRs. MAX_PR_FILE_PAGES is a defensive cap (100 pages * 100/page = 10000 files), not a real
    // GitHub limit, so a malformed or malicious Link header can't spin this into an infinite loop.
    private static final int MAX_PR_FILE_PAGES = 100;

    private List<String> getPrFileChanges(Vcs vcs, String[] ownerAndRepo, String apiUrl) {
        List<String> changedFiles = new ArrayList<>();
        String nextUrl = withPerPage(apiUrl);

        for (int page = 0; nextUrl != null && page < MAX_PR_FILE_PAGES; page++) {
            ResponseEntity<String> response = callGitHubApi(vcs, ownerAndRepo, "", nextUrl, HttpMethod.GET);
            if (response == null || response.getStatusCode().value() != 200) {
                log.error("Failed to fetch PR file changes from GitHub, response: {}", response != null ? response.getBody() : "No response");
                break;
            }

            try {
                changedFiles.addAll(parseChangedFilesFromPage(response.getBody()));
            } catch (Exception e) {
                log.error("Error parsing JSON response", e);
                break;
            }

            nextUrl = extractNextPageUrl(response.getHeaders().getFirst(HttpHeaders.LINK));
        }
        return changedFiles;
    }

    // Package-private (not private) so GitHubWebhookServiceTest can exercise the parsing logic -
    // including the previous_filename/rename handling - directly, without standing up an HTTP
    // stack for what's really just a JSON-shape question.
    List<String> parseChangedFilesFromPage(String responseBody) throws JsonProcessingException {
        List<String> files = new ArrayList<>();
        JsonNode rootNode = objectMapper.readTree(responseBody);
        for (JsonNode file : rootNode) {
            files.add(file.path("filename").asText());
            // Renames need the old path too, or a workspace whose path filter only matches the
            // pre-rename location never sees the change that moved it out.
            String previousFilename = file.path("previous_filename").asText(null);
            if (previousFilename != null && !previousFilename.isEmpty()) {
                files.add(previousFilename);
            }
        }
        return files;
    }

    String withPerPage(String apiUrl) {
        return apiUrl + (apiUrl.contains("?") ? "&" : "?") + "per_page=100";
    }

    // Parses a GitHub RFC 5988 Link header, e.g.:
    // <https://api.github.com/.../files?page=2>; rel="next", <...>; rel="last"
    // Returns the rel="next" URL, or null once there isn't one (the last page).
    String extractNextPageUrl(String linkHeader) {
        if (linkHeader == null || linkHeader.isBlank()) {
            return null;
        }
        for (String link : linkHeader.split(",")) {
            String[] segments = link.split(";");
            if (segments.length < 2) {
                continue;
            }
            boolean isNext = false;
            for (int i = 1; i < segments.length; i++) {
                if (segments[i].trim().equals("rel=\"next\"")) {
                    isNext = true;
                    break;
                }
            }
            String urlSegment = segments[0].trim();
            if (isNext && urlSegment.startsWith("<") && urlSegment.endsWith(">")) {
                return urlSegment.substring(1, urlSegment.length() - 1);
            }
        }
        return null;
    }

    private String webhookUpdateBody(Vcs vcs, String[] ownerAndRepo, String hookUrl,
            String events, String webhookUrl, String secret) {
        String eventsOnly = "{\"active\":true,\"events\":[" + events + "]}";
        if (!reconcileWebhookUrl) {
            return eventsOnly;
        }
        // GitHub's hook PATCH can remove an omitted secret. Preserve the remote
        // format/TLS settings and resend our stored secret, never GitHub's masked one.
        ResponseEntity<String> existing = callGitHubApi(vcs, ownerAndRepo, "", hookUrl, HttpMethod.GET);
        if (existing == null) {
            throw new IllegalStateException("Cannot read the GitHub webhook configuration");
        }
        JsonNode config;
        try {
            config = objectMapper.readTree(existing.getBody()).path("config");
        } catch (Exception e) {
            throw new IllegalStateException("Invalid GitHub webhook configuration");
        }
        if (webhookUrl.equals(config.path("url").asText())) {
            return eventsOnly;
        }
        String contentType = config.path("content_type").asText();
        String tls = config.path("insecure_ssl").asText();
        if (!("json".equals(contentType) || "form".equals(contentType))
                || !("0".equals(tls) || "1".equals(tls)) || secret == null || secret.isBlank()) {
            throw new IllegalStateException("Cannot preserve the GitHub webhook signing or delivery settings");
        }
        var updatedConfig = objectMapper.createObjectNode()
                .put("url", webhookUrl).put("secret", secret)
                .put("content_type", contentType).put("insecure_ssl", tls);
        return "{\"active\":true,\"events\":[" + events + "],\"config\":" + updatedConfig + "}";
    }

    public String createOrUpdateWebhook(Workspace workspace, Webhook webhook) {
        String id = webhook.getRemoteHookId();
        String secret = Base64.getEncoder()
                .encodeToString(workspace.getId().toString().getBytes(StandardCharsets.UTF_8));
        String webhookUrl = String.format("%s/webhook/v1/%s", apiBaseUrl, webhook.getId().toString());
        String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());

        String events = webhook.getEvents().stream().map(WebhookEvent::getEvent).distinct()
                .map(s -> "\"" + String.valueOf(s).toLowerCase() + "\"")
                .collect(Collectors.joining(","));

        // If any event has PR workflow enabled, also subscribe to issue_comment events
        boolean hasPrWorkflow = webhook.getEvents().stream()
                .anyMatch(WebhookEvent::isPrWorkflowEnabled);
        if (hasPrWorkflow && !events.contains("issue_comment")) {
            events += ",\"issue_comment\"";
        }
        String body = "";
        String apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/hooks";
        HttpMethod httpMethod = HttpMethod.POST;

        if (id != null) {
            apiUrl = apiUrl + "/" + webhook.getRemoteHookId();
            body = webhookUpdateBody(workspace.getVcs(), ownerAndRepo, apiUrl, events, webhookUrl, secret);
            httpMethod = HttpMethod.PATCH;
        } else {
            body = "{\"name\":\"web\",\"active\":true,\"events\":[" + events + "],\"config\":{\"url\":\""
                    + webhookUrl
                    + "\",\"secret\":\"" + secret + "\",\"content_type\":\"json\",\"insecure_ssl\":\"" + insecureSsl + "\"}}";
        }

        ResponseEntity<String> response = callGitHubApi(workspace.getVcs(), ownerAndRepo, body, apiUrl,
                httpMethod);
        // Extract the id from the response
        if (response != null && (response.getStatusCode().value() == 201 || response.getStatusCode().value() == 200)) {
            if (id == null) {
                ObjectMapper objectMapper = new ObjectMapper();
                try {
                    JsonNode rootNode = objectMapper.readTree(response.getBody());
                    id = rootNode.path("id").asText();
                } catch (Exception e) {
                    log.error("Error parsing JSON response", e);
                }
            }

            log.info("GitHub Hook created/updated successfully for workspace {}/{} with id {}",
                    workspace.getOrganization().getName(), workspace.getName(), id);
        }

        return id;

    }

    public boolean deleteWebhook(Workspace workspace, String webhookRemoteId) {
        String apiUrl = webhookRemoteId;
        String ownerAndRepo[] = extractOwnerAndRepo(workspace.getSource());

        // Previously the remote_hook_id is the whole URL of the webhook, hence the
        // below check. This can be removed in a major version upgrade.
        if (!webhookRemoteId.substring(0, 4).equals("http")) {
            apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/hooks/"
                    + webhookRemoteId;
        }

        ResponseEntity<String> response;
        try {
            response = callGitHubApi(workspace.getVcs(), ownerAndRepo, "", apiUrl, HttpMethod.DELETE);
        } catch (HttpClientErrorException.NotFound _) {
            log.info("Webhook {} on repository {} no longer exists on GitHub", webhookRemoteId, workspace.getSource());
            return true;
        }
        if (response == null) {
            log.error("Failed to delete webhook with remote hook id {} on repository {}/{}", webhookRemoteId,
                    ownerAndRepo[0], ownerAndRepo[1]);
            return false;
        }

        if (response.getStatusCode().is2xxSuccessful()) {
            log.info("Webhook with remote hook id {} on repository {} deleted successfully", webhookRemoteId,
                    workspace.getSource());
            return true;
        }
        log.warn("Failed to delete webhook with remote hook id {} on repository {}, message {}", webhookRemoteId,
                workspace.getSource(), response.getBody());
        return false;
    }

    public String postPrComment(Job job, String markdownBody) {
        Workspace workspace = job.getWorkspace();
        String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
        String apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo)
                + "/issues/" + job.getPrNumber() + "/comments";

        String escapedBody = escapeJsonString(markdownBody);
        String body = "{\"body\":\"" + escapedBody + "\"}";

        ResponseEntity<String> response = callGitHubApi(workspace.getVcs(), ownerAndRepo, body, apiUrl, HttpMethod.POST);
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
        String apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo)
                + "/issues/comments/" + commentId;

        String escapedBody = escapeJsonString(markdownBody);
        String body = "{\"body\":\"" + escapedBody + "\"}";

        ResponseEntity<String> response = callGitHubApi(workspace.getVcs(), ownerAndRepo, body, apiUrl, HttpMethod.PATCH);
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            log.info("PR comment {} updated successfully on workspace {}", commentId, workspace.getName());
            return true;
        }
        log.error("Failed to update PR comment {} on workspace {}", commentId, workspace.getName());
        return false;
    }

    public void addCommentReaction(Workspace workspace, String commentId, String reactionContent) {
        String[] ownerAndRepo = extractOwnerAndRepo(workspace.getSource());
        String apiUrl = workspace.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo)
                + "/issues/comments/" + commentId + "/reactions";

        ResponseEntity<String> response = callGitHubApi(workspace.getVcs(), ownerAndRepo,
                "{\"content\":\"" + reactionContent + "\"}", apiUrl, HttpMethod.POST);
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            log.info("Added {} reaction to PR comment {} in workspace {}", reactionContent, commentId, workspace.getName());
        } else {
            log.error("Failed to add reaction to PR comment {} in workspace {}", commentId, workspace.getName());
        }
    }

    /**
     * GitHub logins, checked before one goes into the API path: alphanumerics and hyphens, the underscore
     * and enterprise shortcode of Enterprise Managed Users ("alice_acme"), and the "[bot]" suffix of app
     * accounts. None of these characters can change the path.
     */
    static final Pattern GITHUB_LOGIN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,99}(\\[bot])?$");

    /**
     * The user's permission on the workspace repository, as GitHub's legacy "permission" field reports it
     * ("admin", "write", "read" or "none"). Empty when GitHub could not be asked or did not answer, so a
     * caller that gates on it can refuse.
     */
    public Optional<String> getRepositoryPermission(Vcs vcs, String source, String username) {
        if (username == null || !GITHUB_LOGIN.matcher(username).matches()) {
            log.warn("Not a GitHub login, permission not checked: {}", username);
            return Optional.empty();
        }
        String[] ownerAndRepo = extractOwnerAndRepo(source);
        String apiUrl = vcs.getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/collaborators/"
                + username + "/permission";
        try {
            ResponseEntity<String> response = callGitHubApi(vcs, ownerAndRepo, null, apiUrl, HttpMethod.GET);
            if (response == null || !response.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read the permission of {} on {}", username, String.join("/", ownerAndRepo));
                return Optional.empty();
            }
            String permission = objectMapper.readTree(response.getBody()).path("permission").asText("");
            return permission.isEmpty() ? Optional.empty() : Optional.of(permission);
        } catch (Exception e) {
            log.error("Could not read the permission of {} on {}: {}", username, String.join("/", ownerAndRepo),
                    e.getMessage());
            return Optional.empty();
        }
    }

    static final String REVIEW_DECISION_QUERY = "query($owner: String!, $name: String!, $number: Int!) {"
            + " repository(owner: $owner, name: $name) { pullRequest(number: $number) { reviewDecision headRefOid state } } }";

    /**
     * The review decision of a pull request (GraphQL {@code reviewDecision}), which applies branch
     * protection, dismissed and stale reviews and required code owner review. Needs the "Pull requests:
     * read" permission. Empty when GitHub could not be asked, so a caller that gates on it can refuse.
     */
    public Optional<PullRequestApproval> getPullRequestApproval(Vcs vcs, String source, int prNumber) {
        String[] ownerAndRepo = extractOwnerAndRepo(source);
        if (prNumber <= 0 || ownerAndRepo == null || ownerAndRepo.length < 2) {
            return Optional.empty();
        }
        String repository = String.join("/", ownerAndRepo);
        try {
            ObjectNode variables = objectMapper.createObjectNode()
                    .put("owner", ownerAndRepo[0])
                    .put("name", ownerAndRepo[1])
                    .put("number", prNumber);
            ObjectNode query = objectMapper.createObjectNode().put("query", REVIEW_DECISION_QUERY);
            query.set("variables", variables);
            ResponseEntity<String> response = callGitHubGraphql(vcs, ownerAndRepo,
                    objectMapper.writeValueAsString(query));
            if (response == null || !response.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read the review decision of pull request {} on {}", prNumber, repository);
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode pullRequest = root.path("data").path("repository").path("pullRequest");
            if (root.hasNonNull("errors") || !pullRequest.isObject()) {
                if (isForbidden(root.path("errors"))) {
                    log.error(MISSING_PULL_REQUESTS_READ, prNumber, repository);
                } else {
                    log.error("Could not read the review decision of pull request {} on {}: {}", prNumber,
                            repository, root.path("errors"));
                }
                return Optional.empty();
            }
            // Null when no branch protection requires a review: not approved under the repository's rules.
            String decision = pullRequest.path("reviewDecision").asText("");
            String headSha = pullRequest.path("headRefOid").asText(null);
            return Optional.of(new PullRequestApproval("APPROVED".equals(decision),
                    decision.isEmpty() ? PullRequestApproval.NO_REVIEW_REQUIRED : decision, headSha,
                    pullRequest.path("state").asText(null)));
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error(MISSING_PULL_REQUESTS_READ, prNumber, repository);
            return Optional.empty();
        } catch (Exception e) {
            log.error("Could not read the review decision of pull request {} on {}: {}", prNumber, repository,
                    e.getMessage());
            return Optional.empty();
        }
    }

    /** Not a temporary error: retrying the comment will not help until the permission is granted. */
    private static final String MISSING_PULL_REQUESTS_READ = "GitHub refused to read the review decision of pull request {}"
            + " on {}: the VCS connection needs the \"Pull requests: read\" permission for the \"approved\" level";

    /** GraphQL reports a missing permission in the body, with a 200 status. */
    private static boolean isForbidden(JsonNode errors) {
        for (JsonNode error : errors) {
            if ("FORBIDDEN".equals(error.path("type").asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The GraphQL endpoint for a REST API URL: {@code https://api.github.com/graphql} on github.com,
     * {@code https://HOST/api/graphql} on GitHub Enterprise Server ({@code https://HOST/api/v3}).
     */
    static String graphqlUrl(String apiUrl) {
        String base = apiUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/api/v3")) {
            return base.substring(0, base.length() - "/v3".length()) + "/graphql";
        }
        return base + "/graphql";
    }

    /**
     * The GraphQL URL sits outside the REST base path on GitHub Enterprise Server, so the REST check
     * ({@link VcsApiUrlValidator#isAllowedForVcs}) cannot be used. It must still be on the same origin as the
     * configured API URL, with no query, fragment or user info.
     */
    static boolean isAllowedGraphqlUrl(String apiUrl, String graphqlUrl) {
        try {
            URI base = new URI(apiUrl.trim());
            URI candidate = new URI(graphqlUrl);
            return VcsApiUrlValidator.isSameOrigin(base, candidate)
                    && candidate.getRawQuery() == null
                    && candidate.getRawFragment() == null
                    && candidate.getRawPath() != null
                    && candidate.getRawPath().endsWith("/graphql")
                    && !candidate.getRawPath().contains("..");
        } catch (Exception e) {
            return false;
        }
    }

    public WebhookResult parseGitHubPayload(String jsonPayload, Map<String, String> headers, Vcs vcs) {
        WebhookResult result = new WebhookResult();
        result.setBranch("");
        result.setVia(JobVia.GITHUB.getValue());
        result.setValid(true);
        return handleEvent(jsonPayload, result, headers, vcs, null);
    }

    public WebhookResult parseGitHubPayload(String jsonPayload, Map<String, String> headers) {
        return parseGitHubPayload(jsonPayload, headers, null);
    }

    public List<String> fetchPrFileChanges(Vcs vcs, String source, String prFilesUrl) {
        String[] ownerAndRepo = extractOwnerAndRepo(source);
        if (!isExpectedRepoPath(vcs, ownerAndRepo, prFilesUrl)) {
            log.warn("Blocked GitHub PR files request targeting a repository path outside workspace source");
            return List.of();
        }
        return getPrFileChanges(vcs, ownerAndRepo, prFilesUrl);
    }

    public boolean resolvePrDetails(Vcs vcs, String source, String prDetailsUrl, WebhookResult result) {
        String[] ownerAndRepo = extractOwnerAndRepo(source);
        if (!isExpectedRepoPath(vcs, ownerAndRepo, prDetailsUrl)) {
            log.warn("Blocked GitHub PR details request targeting a repository path outside workspace source");
            return false;
        }
        ResponseEntity<String> prResponse = callGitHubApi(vcs, ownerAndRepo, null, prDetailsUrl, HttpMethod.GET);
        if (prResponse == null || !prResponse.getStatusCode().is2xxSuccessful()) {
            log.error("Failed to resolve PR details from {}", prDetailsUrl);
            return false;
        }
        try {
            JsonNode prNode = objectMapper.readTree(prResponse.getBody());
            result.setCommit(prNode.path("head").path("sha").asText());
            result.setBranch(prNode.path("head").path("ref").asText());
            result.setBaseBranch(prNode.path("base").path("ref").asText(null));
            return true;
        } catch (Exception e) {
            log.error("Error parsing PR details from {}", prDetailsUrl, e);
            return false;
        }
    }

    /** @param tagEvents also subscribe to "create", so modules of the repository hear about new tags */
    public String createOrUpdateRepoWebhook(RepoWebhook repoWebhook, Set<WebhookEventType> eventTypes,
            boolean hasPrWorkflow, boolean tagEvents) {
        String id = repoWebhook.getRemoteHookId();
        String webhookUrl = String.format("%s/webhook/v2/%s", apiBaseUrl, repoWebhook.getId().toString());
        String[] ownerAndRepo = extractOwnerAndRepo(repoWebhook.getRepositoryUrl());

        List<String> eventNames = new ArrayList<>(eventTypes.stream().map(e -> e.name().toLowerCase()).toList());
        if (hasPrWorkflow && !eventNames.contains("issue_comment")) {
            eventNames.add("issue_comment");
        }
        if (tagEvents) {
            eventNames.add("create");
        }
        String events = eventNames.stream().map(e -> "\"" + e + "\"").collect(Collectors.joining(","));

        String hooksUrl = repoWebhook.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/hooks";

        if (id != null && !id.isEmpty()) {
            try {
                String body = webhookUpdateBody(repoWebhook.getVcs(), ownerAndRepo, hooksUrl + "/" + id,
                        events, webhookUrl, repoWebhook.getWebhookSecret());
                ResponseEntity<String> updated = callGitHubApi(repoWebhook.getVcs(), ownerAndRepo, body, hooksUrl + "/" + id, HttpMethod.PATCH);
                if (updated == null) {
                    throw new IllegalStateException("The GitHub repository webhook of "
                            + repoWebhook.getRepositoryUrl() + " was not updated: no access token for the repository");
                }
                log.info("GitHub repo webhook {} updated", id);
                return id;
            } catch (HttpClientErrorException.NotFound _) {
                // The hook was deleted on GitHub (or never existed under this id). Keeping the stored id
                // would fail every later sync with the same 404, so register it again. When the 404 is
                // really a repository the connection cannot see, GitHub answers the create with an error
                // too, and that one is raised for the caller to report.
                log.warn("GitHub repo webhook {} of {} no longer exists, creating it again",
                        id, repoWebhook.getRepositoryUrl());
                id = null;
            }
        }

        String body = "{\"name\":\"web\",\"active\":true,\"events\":[" + events + "],\"config\":{\"url\":\""
                + webhookUrl
                + "\",\"secret\":\"" + repoWebhook.getWebhookSecret() + "\",\"content_type\":\"json\",\"insecure_ssl\":\"" + insecureSsl + "\"}}";
        ResponseEntity<String> response = callGitHubApi(repoWebhook.getVcs(), ownerAndRepo, body, hooksUrl, HttpMethod.POST);
        if (response != null && (response.getStatusCode().value() == 201 || response.getStatusCode().value() == 200)) {
            try {
                id = objectMapper.readTree(response.getBody()).path("id").asText();
            } catch (Exception e) {
                log.error("Error parsing JSON response", e);
            }
            log.info("GitHub repo webhook created successfully with id {}", id);
        }
        if (id == null || id.isBlank()) {
            // Without an id the stored (possibly deleted) one would be kept and the sync reported as done.
            throw new IllegalStateException("The GitHub repository webhook of " + repoWebhook.getRepositoryUrl()
                    + " was not created (" + (response == null ? "no access token for the repository" : "no id returned") + ")");
        }

        return id;
    }

    public void deleteRepoWebhook(RepoWebhook repoWebhook) {
        if (repoWebhook.getRemoteHookId() == null || repoWebhook.getRemoteHookId().isEmpty()) {
            log.warn("No remote hook id found for repo webhook {}, skipping deletion", repoWebhook.getId());
            return;
        }
        String[] ownerAndRepo = extractOwnerAndRepo(repoWebhook.getRepositoryUrl());
        String apiUrl = repoWebhook.getVcs().getApiUrl() + "/repos/" + String.join("/", ownerAndRepo) + "/hooks/" + repoWebhook.getRemoteHookId();

        ResponseEntity<String> response = callGitHubApi(repoWebhook.getVcs(), ownerAndRepo, "", apiUrl, HttpMethod.DELETE);
        if (response == null) {
            log.error("Failed to delete repo webhook with remote hook id {}", repoWebhook.getRemoteHookId());
            return;
        }

        if (response.getStatusCode().value() == 204) {
            log.info("Repo webhook with remote hook id {} deleted successfully", repoWebhook.getRemoteHookId());
        } else {
            log.warn("Failed to delete repo webhook with remote hook id {}, message {}", repoWebhook.getRemoteHookId(), response.getBody());
        }
    }

    private ResponseEntity<String> callGitHubApi(Vcs vcs, String[] ownerAndRepo, String body, String apiUrl,
            HttpMethod httpMethod) {
        if (ownerAndRepo == null || ownerAndRepo.length < 2
                || ownerAndRepo[0] == null || ownerAndRepo[0].isBlank()
                || ownerAndRepo[1] == null || ownerAndRepo[1].isBlank()) {
            log.warn("Blocked GitHub API request: unable to determine repository owner and name");
            return null;
        }
        if (!VcsApiUrlValidator.isAllowedForVcs(vcs, apiUrl)) {
            log.warn("Blocked GitHub API request to URL outside configured VCS API origin");
            return null;
        }

        HttpHeaders headers = gitHubHeaders(vcs, ownerAndRepo);
        if (headers == null) {
            return null;
        }
        return makeApiRequest(headers, body, apiUrl, httpMethod);
    }

    /**
     * POSTs a GraphQL query. The URL comes from the configured API URL, never from a payload; on GitHub
     * Enterprise Server it sits outside the REST base path, so it does not go through the REST URL check.
     */
    private ResponseEntity<String> callGitHubGraphql(Vcs vcs, String[] ownerAndRepo, String body) {
        if (vcs == null || vcs.getApiUrl() == null || vcs.getApiUrl().isBlank()
                || ownerAndRepo == null || ownerAndRepo.length < 2
                || ownerAndRepo[0] == null || ownerAndRepo[0].isBlank()
                || ownerAndRepo[1] == null || ownerAndRepo[1].isBlank()) {
            log.warn("Blocked GitHub GraphQL request: no API URL or repository");
            return null;
        }
        String url = graphqlUrl(vcs.getApiUrl());
        if (!isAllowedGraphqlUrl(vcs.getApiUrl(), url)) {
            log.warn("Blocked GitHub GraphQL request to a URL outside the configured VCS API origin");
            return null;
        }
        HttpHeaders headers = gitHubHeaders(vcs, ownerAndRepo);
        if (headers == null) {
            return null;
        }
        return makeApiRequest(headers, body, url, HttpMethod.POST);
    }

    private HttpHeaders gitHubHeaders(Vcs vcs, String[] ownerAndRepo) {
        String token;
        try {
            token = tokenService.getAccessToken(ownerAndRepo, vcs);
        } catch (JsonProcessingException | NoSuchAlgorithmException | InvalidKeySpecException
                | io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException e) {
            log.error("Error retrieving tokens for access to owner/organization {}, error {}", ownerAndRepo[0], e);
            return null;
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/vnd.github+json");
        headers.set("Authorization", "Bearer " + token);
        headers.set("X-GitHub-Api-Version", "2022-11-28");
        return headers;
    }
}
