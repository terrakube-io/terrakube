package io.terrakube.api.plugin.vcs.provider.gitlab;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.http.RestClientFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import io.terrakube.api.plugin.vcs.PullRequestApproval;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.plugin.vcs.WebhookResult;
import io.terrakube.api.plugin.vcs.WebhookServiceBase;
import io.terrakube.api.rs.workspace.Workspace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Service
@Slf4j
public class GitLabWebhookService extends WebhookServiceBase {

    private static final String FIELD_TARGET_BRANCH = "target_branch";
    private static final int COMMIT_STATUS_ATTEMPTS = 3;
    private static final Duration COMMIT_STATUS_RETRY_DELAY = Duration.ofSeconds(1);

    private ObjectMapper objectMapper;
    private String webhookBaseUrl;
    private WebClient.Builder webClientBuilder;
    private String uiUrl;
    private int pagesize = 25;
    private int timeout = 30;
    private final RestClient restClient;
    private final boolean webhookSigningTokenEnabled;

    // RestTemplate's HttpURLConnection failed a same-protocol redirect of a POST/PUT ("cannot retry
    // due to redirection") with a ResourceAccessException. A redirect stays an error, so a moved
    // GitLab API never leaves a hook unsaved without a trace.
    private static final RestClient.ResponseSpec.ErrorHandler REDIRECT_IS_AN_ERROR = (request, response) -> {
        throw new ResourceAccessException("GitLab answered " + request.getMethod() + " with redirect status "
                + response.getStatusCode().value() + "; the hook was not saved");
    };

    public GitLabWebhookService(ObjectMapper objectMapper, @Value("#{@publicUrls.webhookBaseUrl()}") String webhookBaseUrl, @Value("${io.terrakube.ui.url}") String uiUrl, WebClient.Builder webClientBuilder, @Value("${io.terrakube.vcs.gitlab.timeout}") int timeout, @Value("${io.terrakube.vcs.gitlab.pageSize}") int pageSize) {
        this(objectMapper, webhookBaseUrl, uiUrl, webClientBuilder, timeout, pageSize, true);
    }

    @Autowired
    public GitLabWebhookService(ObjectMapper objectMapper, @Value("#{@publicUrls.webhookBaseUrl()}") String webhookBaseUrl, @Value("${io.terrakube.ui.url}") String uiUrl, WebClient.Builder webClientBuilder, @Value("${io.terrakube.vcs.gitlab.timeout}") int timeout, @Value("${io.terrakube.vcs.gitlab.pageSize}") int pageSize, @Value("${io.terrakube.vcs.gitlab.webhook-signing-token:true}") boolean webhookSigningTokenEnabled) {
        this.objectMapper = objectMapper;
        this.webhookBaseUrl = webhookBaseUrl;
        this.webClientBuilder = webClientBuilder;
        this.uiUrl = uiUrl;
        this.pagesize = pageSize;
        this.timeout = timeout;
        this.webhookSigningTokenEnabled = webhookSigningTokenEnabled;
        // Hook create/update only (POST/PUT). noRedirects never follows a redirect, whatever the
        // method; a 3xx comes back as a response and REDIRECT_IS_AN_ERROR fails the call. A timeout
        // of 0 or less would mean "wait forever" to HttpURLConnection, so it gets the standard read
        // timeout instead.
        Duration readTimeout = timeout > 0 ? Duration.ofSeconds(timeout) : RestClientFactory.DEFAULT_READ_TIMEOUT;
        this.restClient = RestClientFactory.builder(
                RestClientFactory.noRedirects(RestClientFactory.DEFAULT_CONNECT_TIMEOUT, readTimeout))
                .build();
    }

    public WebhookResult processWebhook(String jsonPayload, Map<String, String> headers, String token, Workspace workspace) {
        WebhookResult result = new WebhookResult();
        result.setBranch("");
        result.setVia(JobVia.GITLAB.getValue());
        try {
            // Verify the GitLab token
            String tokenHeader = headers.get("x-gitlab-token");
            if (tokenHeader == null || !tokenHeader.equals(token)) {
                log.error("X-Gitlab-Token header is missing or doesn't match!");
                result.setValid(false);
                return result;
            }

            result.setValid(true);

            log.info("Parsing GitLab webhook payload");

            // Extract event
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            String event = rootNode.path("object_kind").asText();
            result.setEvent(event);

            if (event.equals("push")) {
                // Extract branch from the ref
                String[] ref = rootNode.path("ref").asText().split("/");
                String[] extractedBranch = Arrays.copyOfRange(ref, 2, ref.length);
                result.setBranch(String.join("/", extractedBranch));

                // Extract the user who triggered the webhook
                JsonNode userNode = rootNode.path("user_username");
                String user = userNode.asText();
                result.setCreatedBy(user);

                result.setFileChanges(new ArrayList());
                try {
                    GitlabWebhookModel gitlabWebhookModel = new ObjectMapper().readValue(jsonPayload, GitlabWebhookModel.class);
                    result.setCommit(gitlabWebhookModel.getCheckoutSha());

                    WebhookResult finalResult = result;
                    gitlabWebhookModel.getCommits().forEach(commitData -> {

                        for (String gitlabmodified : commitData.getModified()) {
                            finalResult.getFileChanges().add(gitlabmodified);
                            log.info("Modified GitLab Object: {}", gitlabmodified);
                        }

                        for (String gitlabRemoved : commitData.getRemoved()) {
                            finalResult.getFileChanges().add(gitlabRemoved);
                            log.info("Removed GitLab Object: {}", gitlabRemoved);
                        }

                        for (String gitlabAdded : commitData.getAdded()) {
                            log.info("New GitLab Object: {}", gitlabAdded);
                            finalResult.getFileChanges().add(gitlabAdded);
                        }
                    });
                    return finalResult;
                } catch (JsonProcessingException e) {
                    log.error(e.getMessage());
                }

            } else if (event.equals("merge_request")) {
                return handleMergeRequestEvent(result, jsonPayload, workspace);
            } else if (event.equals("note")) {
                return handleNoteEvent(result, jsonPayload, workspace);
            } else if (event.equals("release")) {
                return handleReleaseEvent(result, jsonPayload);
            }


        } catch (JsonProcessingException e) {
            log.error("Error parsing JSON payload", e);
        } catch (IOException e) {
            log.error("Error parsing", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result;
    }

    private WebhookResult handleMergeRequestEvent(WebhookResult result, String jsonPayload, Workspace workspace) throws IOException, InterruptedException {
        try {
            GitlabMergeRequestModel mrModel = objectMapper.readValue(jsonPayload, GitlabMergeRequestModel.class);
            JsonNode rootNode = objectMapper.readTree(jsonPayload);

            String action = mrModel.getObjectAttributes().getAction();

            if ("update".equals(action) && !isCodeChangeUpdate(rootNode)) {
                log.info("Ignoring GitLab MR update event with no source branch change (metadata-only update)");
                result.setValid(false);
                return result;
            }

            switch (action) {
                case "open":
                case "update":
                    log.info("New merge request {}: {}", action, mrModel.getObjectAttributes().getTitle());
                    result.setBranch(mrModel.getObjectAttributes().getSourceBranch());
                    result.setBaseBranch(mrModel.getObjectAttributes().getTargetBranch());
                    result.setCreatedBy("system");
                    result.setPrNumber(mrModel.getObjectAttributes().getIid());

                    if (mrModel.getObjectAttributes().getLastCommit() != null) {
                        result.setCommit(mrModel.getObjectAttributes().getLastCommit().getId());
                    }

                    result.setFileChanges(fetchPrFileChanges(workspace.getVcs(), workspace.getSource(),
                            mrModel.getObjectAttributes().getIid().toString()));

                    log.info("Processing merge request event: {} - {} ({})",
                            mrModel.getObjectAttributes().getAction(),
                            mrModel.getObjectAttributes().getTitle(),
                            mrModel.getObjectAttributes().getState());
                    break;
                default:
                    log.info("Merge request action '{}' for: {} not supported", action, mrModel.getObjectAttributes().getTitle());
            }

        } catch (JsonProcessingException e) {
            log.error("Error parsing merge request event payload: {}", e.getMessage());
        }

        return result;
    }

    /**
     * GitLab emits a {@code merge_request} event with action {@code update} for every metadata
     * change on an MR: resolving a thread, editing the title or description, adding labels or
     * reviewers, approvals, merge status recomputation. None of those change the code being
     * planned.
     * <p>
     * {@code object_attributes.oldrev} is only populated when the source branch head actually
     * moved (new commits pushed, rebase, or a suggestion applied), so it is the reliable signal
     * that a re-plan is warranted. Retargeting the MR changes the effective diff without moving
     * the source branch, so {@code changes.target_branch} counts as well.
     */
    private boolean isCodeChangeUpdate(JsonNode rootNode) {
        String oldrev = rootNode.path("object_attributes").path("oldrev").asText("");
        if (!oldrev.isEmpty()) {
            return true;
        }
        return rootNode.path("changes").has(FIELD_TARGET_BRANCH);
    }

    private WebhookResult handleNoteEvent(WebhookResult result, String jsonPayload, Workspace workspace) {
        try {
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            JsonNode noteNode = rootNode.path("object_attributes");
            String noteableType = noteNode.path("noteable_type").asText();

            if (!"MergeRequest".equals(noteableType)) {
                result.setValid(false);
                return result;
            }

            String commentBody = noteNode.path("note").asText().trim();
            String command = parseTerrakubeCommand(commentBody);
            if (command == null) {
                result.setValid(false);
                return result;
            }

            result.setPrComment(true);
            result.setCommentBody(commentBody);
            result.setCommentCommand(command);
            result.setCommentId(noteNode.path("id").asText());
            result.setEvent("note");
            result.setCreatedBy(rootNode.path("user").path("username").asText());
            result.setCommentAuthorId(rootNode.path("user").path("id").asText(""));

            JsonNode mrNode = rootNode.path("merge_request");
            if (mrNode.isMissingNode() || !mrNode.has("iid")) {
                result.setValid(false);
                return result;
            }
            result.setBranch(mrNode.path("source_branch").asText());
            result.setBaseBranch(mrNode.path(FIELD_TARGET_BRANCH).asText(null));
            result.setPrNumber(mrNode.path("iid").asInt());

            if (mrNode.has("last_commit")) {
                result.setCommit(mrNode.path("last_commit").path("id").asText());
            }

            result.setFileChanges(fetchPrFileChanges(workspace.getVcs(), workspace.getSource(),
                    String.valueOf(mrNode.path("iid").asInt())));

        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                log.error("Interrupted while parsing note event: {}", e.getMessage());
                Thread.currentThread().interrupt();
            }
            log.error("Error handling note event", e);
            result.setValid(false);
        }
        return result;
    }

    private WebhookResult handleReleaseEvent(WebhookResult result, String jsonPayload) {
        try {
            GitlabReleaseModel releaseModel = objectMapper.readValue(jsonPayload, GitlabReleaseModel.class);

            String action = releaseModel.getAction();
            String tagName = releaseModel.getTag();
            String releaseName = releaseModel.getName();

            log.info("Processing GitLab release event: {} - {} (tag: {})", action, releaseName, tagName);

            result.setBranch(tagName);
            result.setCreatedBy("system");

            switch (action) {
                case "create":
                    log.info("New release created: {} with tag {}", releaseName, tagName);
                    result.setEvent("release");
                    result.setValid(true);
                    result.setRelease(true);
                    result.setBranch(releaseName);
                    result.setTag(tagName);
                    break;
                default:
                    log.info("Release action '{}' for: {} not specifically handled", action, releaseName);
            }

        } catch (JsonProcessingException e) {
            log.error("Error parsing release event payload: {}", e.getMessage());
        }

        return result;
    }


    private List<String> getFileChanges(String mergeRequestIid, String projectId, String accessToken, String apiUrl) {
        List<String> fileChanges = new ArrayList<>();

        try {
            WebClient webClient = webClientBuilder
                    .clone()
                    .baseUrl(apiUrl)
                    .defaultHeader("Authorization", "Bearer " + accessToken)
                    .defaultHeader("Content-Type", "application/json")
                    .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                    .filter(ExchangeFilterFunction.ofRequestProcessor(clientRequest -> {
                        log.debug("WebClient Request: {} {}", clientRequest.method(), clientRequest.url());
                        clientRequest.headers().forEach((name, values) ->
                                log.debug("Request Header: {}: {}", name, String.join(", ", values)));
                        return Mono.just(clientRequest);
                    }))
                    .filter(ExchangeFilterFunction.ofResponseProcessor(clientResponse -> {
                        log.debug("WebClient Response: {}", clientResponse.statusCode());
                        clientResponse.headers().asHttpHeaders().forEach((name, values) ->
                                log.debug("Response Header: {}: {}", name, String.join(", ", values)));
                        return Mono.just(clientResponse);
                    }))
                    .build();

            AtomicInteger currentPage = new AtomicInteger(1);
            AtomicBoolean hasMorePages = new AtomicBoolean(true);

            log.info("Fetching MR changes for merge request {} in project {}", mergeRequestIid, projectId);
            log.info( "{}/projects/{}/merge_requests/{}/diffs", apiUrl, projectId, mergeRequestIid);
            log.debug("Access Token {}", accessToken);
            log.info("Project ID: {}", projectId);
            log.info("Merge Request ID: {}", mergeRequestIid);
            log.info("Current Page: {}", currentPage.get());
            log.info("Has More Pages: {}", hasMorePages.get());
            while (hasMorePages.get()) {
                try {
                    webClient.get()
                            .uri(uriBuilder -> uriBuilder
                                    .path("/projects/{projectId}/merge_requests/{mergeRequestIid}/diffs")
                                    .queryParam("per_page", "25")
                                    .queryParam("page", currentPage.get())
                                    .build(Map.of("projectId", projectId, "mergeRequestIid", mergeRequestIid)))
                            .exchangeToMono(response -> {
                                if (response.statusCode().is2xxSuccessful()) {
                                    List<String> nextPageHeaders = response.headers().header("x-next-page");
                                    String nextPageHeader = nextPageHeaders.isEmpty() ? null : nextPageHeaders.get(0);

                                    return response.bodyToMono(String.class)
                                            .doOnNext(responseBody -> {
                                                log.debug("Processing page {}: {}", currentPage.get(), responseBody);
                                                try {
                                                    GitlabDiffResponseModel[] diffModels = objectMapper.readValue(
                                                            responseBody,
                                                            GitlabDiffResponseModel[].class
                                                    );

                                                    for (GitlabDiffResponseModel diffModel : diffModels) {

                                                        if (diffModel.getNewPath() != null ) {
                                                            if (!fileChanges.contains(diffModel.getNewPath())) {
                                                                fileChanges.add(diffModel.getNewPath());
                                                                log.debug("Added new path: {}", diffModel.getNewPath());
                                                            }
                                                        }
                                                        // Renamed files need the old path too, or a workspace whose path
                                                        // filter only matches the pre-rename location never sees the
                                                        // change that moved it out.
                                                        if (diffModel.isRenamedFile() && diffModel.getOldPath() != null
                                                                && !diffModel.getOldPath().equals(diffModel.getNewPath())
                                                                && !fileChanges.contains(diffModel.getOldPath())) {
                                                            fileChanges.add(diffModel.getOldPath());
                                                            log.debug("Added old path for rename: {}", diffModel.getOldPath());
                                                        }

                                                        log.debug("Processing diff - Old: {}, New: {}, NewFile: {}, DeletedFile: {}, RenamedFile: {}",
                                                                diffModel.getOldPath(),
                                                                diffModel.getNewPath(),
                                                                diffModel.isNewFile(),
                                                                diffModel.isDeletedFile(),
                                                                diffModel.isRenamedFile()
                                                        );
                                                    }

                                                    if (nextPageHeader == null || nextPageHeader.isEmpty()) {
                                                        hasMorePages.set(false);
                                                        log.debug("No more pages available");
                                                    } else {
                                                        currentPage.set(Integer.parseInt(nextPageHeader));
                                                        log.debug("Moving to next page: {}", currentPage.get());
                                                    }

                                                } catch (Exception e) {
                                                    if (e instanceof InterruptedException) {
                                                        log.error("Interrupted while parsing diff response on page {}: {}", currentPage.get(), e.getMessage());
                                                        Thread.currentThread().interrupt();
                                                    } else {
                                                        log.error("Error parsing diff response on page {}: {}", currentPage.get(), e.getMessage());
                                                    }
                                                    hasMorePages.set(false);
                                                }
                                            });
                                } else {
                                    log.error("Error fetching MR changes on page {}: HTTP {}", currentPage.get(), response.statusCode());
                                    hasMorePages.set(false);
                                    return Mono.empty();
                                }
                            })
                            .block(Duration.ofSeconds(timeout));

                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        log.error("Interrupted while retrieving MR diffs on page {}: {}", currentPage.get(), e.getMessage());
                        Thread.currentThread().interrupt();
                    } else {
                        log.error("Failed to retrieve MR diffs on page {}: {}", currentPage.get(), e.getMessage());
                    }
                    hasMorePages.set(false);
                }
            }

            log.info("Successfully retrieved {} file changes from {} pages for MR {}",
                    fileChanges.size(), currentPage.get() - 1, mergeRequestIid);

        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                log.error("Interrupted while fetching file changes for MR {}: {}", mergeRequestIid, e.getMessage());
                Thread.currentThread().interrupt();
            } else {
                log.error("Error fetching file changes for MR {}: {}", mergeRequestIid, e.getMessage());
            }
        }

        return fileChanges;
    }


    public String createOrUpdateWebhook(Workspace workspace, Webhook webhook) {
        String remoteHookId = webhook.getRemoteHookId();
        String secret = Base64.getEncoder()
                .encodeToString(workspace.getId().toString().getBytes(StandardCharsets.UTF_8));

        String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
        String token = workspace.getVcs().getAccessToken();
        String webhookUrl = String.format("%s/webhook/v1/%s", webhookBaseUrl, webhook.getId());

        // Create the headers
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/json");
        headers.set("Content-Type", "application/json");
        headers.set("Authorization", "Bearer " + workspace.getVcs().getAccessToken());

        // Check if any event has PR workflow enabled
        boolean hasPrWorkflow = webhook.getEvents() != null && webhook.getEvents().stream()
                .anyMatch(e -> e.isPrWorkflowEnabled());
        String noteEvents = hasPrWorkflow ? ", \"note_events\": true" : "";

        // Create the body
        String body = "{\"url\":\"" + webhookUrl
                + "\",\"push_events\":\"true\", \"merge_requests_events\": \"true\", \"releases_events\": true" + noteEvents + ", \"enable_ssl_verification\":\"false\",\"token\":\"" + secret + "\"}";

        log.info(body);
        String projectId;
        try {
            log.info("Search gitlab project id using {}, {}", ownerAndRepo, workspace.getVcs().getApiUrl());
            projectId = getGitlabProjectId(ownerAndRepo, token, workspace.getVcs().getApiUrl());
        } catch (IOException e) {
            log.error(e.getMessage());
            throw new IllegalStateException("Could not resolve the GitLab project of " + workspace.getSource(), e);
        } catch (InterruptedException e) {
            log.error(e.getMessage());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted resolving the GitLab project of " + workspace.getSource(), e);
        }


        ResponseEntity<String> response;
        if (remoteHookId == null) {
            URI gitlabUri = UriComponentsBuilder.fromUriString(workspace.getVcs().getApiUrl() + "/projects/" + projectId + "/hooks").build(true).toUri();
            // Make the request using the GitLab API only when the entity is saved
            response = restClient.post()
                    .uri(gitlabUri)
                    .headers(requestHeaders -> requestHeaders.putAll(headers))
                    .body(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::is3xxRedirection, REDIRECT_IS_AN_ERROR)
                    .toEntity(String.class);

            // Extract the id from the response
            if (response.getStatusCode().value() == 201) {
                ObjectMapper objectMapper = new ObjectMapper();
                try {
                    JsonNode rootNode = objectMapper.readTree(response.getBody());
                    remoteHookId = rootNode.path("id").asText();
                } catch (Exception e) {
                    log.error("Error parsing JSON response", e);
                }

                log.info("GitLab Hook created successfully for workspace {}/{} with id {}", workspace.getOrganization().getName(), workspace.getName(), remoteHookId);
            }
        } else {
            URI gitlabUri = UriComponentsBuilder.fromUriString(workspace.getVcs().getApiUrl() + "/projects/" + projectId + "/hooks/" + webhook.getRemoteHookId()).build(true).toUri();
            response = restClient.put()
                    .uri(gitlabUri)
                    .headers(requestHeaders -> requestHeaders.putAll(headers))
                    .body(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::is3xxRedirection, REDIRECT_IS_AN_ERROR)
                    .toEntity(String.class);
            log.info("GitLab Hook updating Status {} for workspace {}/{} with id {}", response.getStatusCode(), workspace.getOrganization().getName(), workspace.getName(), remoteHookId);
        }

        return remoteHookId;
    }

    public String getGitlabProjectId(String ownerAndRepo, String accessToken, String gitlabBaseUrl) throws IOException, InterruptedException {
        AtomicReference<String> projectId = new AtomicReference<>("");

        WebClient webClient = webClientBuilder
                .clone()
                .baseUrl(gitlabBaseUrl)
                .defaultHeader("Authorization", "Bearer " + accessToken)
                .defaultHeader("Content-Type", "application/json")
                .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                .build();

        AtomicInteger currentPage = new AtomicInteger(1);
        AtomicBoolean projectFound = new AtomicBoolean(false);
        AtomicBoolean hasMorePages = new AtomicBoolean(true);

        // First, try to get the project directly
        try {
            String directResponse = webClient.get()
                .uri(uriBuilder -> uriBuilder
                    .path("/projects/{encodedPath}")
                    .build(Map.of("encodedPath", ownerAndRepo)))
                .exchangeToMono(response -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        return response.bodyToMono(String.class);
                    } else {
                        log.info("Direct lookup returned status {} for URL: {}", response.statusCode(), response.request().getURI());
                        return Mono.empty();
                    }
                })
                .block(Duration.ofSeconds(timeout));

            if (directResponse != null && !directResponse.isEmpty()) {
                JsonNode node = objectMapper.readTree(directResponse);
                if (node.has("id")) {
                    projectId.set(node.get("id").asText());
                    projectFound.set(true);
                    log.info("Direct lookup found project id {} for {}", projectId, ownerAndRepo);
                }
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                log.debug("Direct project lookup interrupted for {}: {}", ownerAndRepo, e.getMessage());
                Thread.currentThread().interrupt();
                throw e;
            }
            log.debug("Direct project lookup failed for {}: {}", ownerAndRepo, e.getMessage());
        }

        // If direct lookup failed, paginate through projects
        while (hasMorePages.get() && !projectFound.get()) {
            try {
                webClient.get()
                        .uri(uriBuilder -> uriBuilder
                                .path("/projects")
                                .queryParam("membership", "true")
                                .queryParam("per_page", pagesize)
                                .queryParam("page", currentPage)
                                .queryParam("simple", "true") // Optimize the result set
                                .build())
                        .exchangeToMono(response -> {
                            if (response.statusCode().is2xxSuccessful()) {

                                List<String> nextPageHeaders = response.headers().header("x-next-page");
                                String nextPageHeader = nextPageHeaders.isEmpty() ? null : nextPageHeaders.get(0);

                                return response.bodyToMono(String.class)
                                        .doOnNext(responseBody -> {
                                            try {

                                                JsonNode jsonNode = objectMapper.readTree(responseBody);

                                                for (JsonNode element : jsonNode) {
                                                    if (element.get("path_with_namespace").asText().equals(ownerAndRepo)) {
                                                        projectId.set(element.get("id").asText());
                                                        projectFound.set(true);
                                                        break;
                                                    }
                                                }

                                                if (nextPageHeader == null || nextPageHeader.isEmpty()) {
                                                    hasMorePages.set(false);
                                                } else {
                                                    currentPage.set(Integer.parseInt(nextPageHeader));
                                                }
                                                
                                                log.debug("Processed page {}, hasMorePages={}, projectFound={}", currentPage.get() -1, hasMorePages, projectFound);
                                            } catch (Exception e) {
                                                if (e instanceof InterruptedException) {
                                                    Thread.currentThread().interrupt();
                                                } else {
                                                    log.error("Error parsing response: {}", e.getMessage());
                                                }
                                            }
                                        });
                            } else {
                                log.error("Failed to retrieve project ID. HTTP Status: {}", response.statusCode());
                                hasMorePages.set(false);
                                return Mono.empty();
                            }
                        }).block(Duration.ofSeconds(timeout));
            
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    log.error("Interrupted while retrieving project ID. Error: {}", e.getMessage());
                    Thread.currentThread().interrupt();
                    throw e;
                }
                log.error("Failed to retrieve project ID. Error: {}", e.getMessage());
                throw new IOException("Failed to retrieve the GitLab project id of " + ownerAndRepo, e);
            }
        }
        
        if (projectFound.get()) {
            log.info("Parsed Project ID: {}", projectId);
        } else {
            log.warn("Project with path {} not found after checking all pages", ownerAndRepo);
        }
        
        return projectId.get();
    }

    public boolean deleteWebhook(Workspace workspace, String webhookRemoteId) {
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String projectId = getGitlabProjectId(ownerAndRepo, workspace.getVcs().getAccessToken(), workspace.getVcs().getApiUrl());
            if (projectId == null || projectId.isBlank()) {
                log.warn("Unable to resolve GitLab project ID for {}; keeping remote hook {}",
                        ownerAndRepo, webhookRemoteId);
                return false;
            }
            String apiUrl = workspace.getVcs().getApiUrl() + "/projects/" + projectId + "/hooks/" + webhookRemoteId;

            ResponseEntity<String> response;
            try {
                response = callGitlabApi(workspace.getVcs().getAccessToken(), "", apiUrl, HttpMethod.DELETE);
            } catch (HttpClientErrorException.NotFound _) {
                log.info("Webhook {} on repository {} no longer exists on GitLab", webhookRemoteId, ownerAndRepo);
                return true;
            }
            if (response != null && response.getStatusCode().is2xxSuccessful()) {
                log.info("Webhook with remote hook id {} on repository {} deleted successfully", webhookRemoteId, ownerAndRepo);
                return true;
            }
            log.warn("Failed to delete webhook with remote hook id {} on repository {}, message {}",
                    webhookRemoteId, ownerAndRepo, response != null ? response.getBody() : "no response");
            return false;
        } catch (IOException e) {
            log.error("Failed to delete webhook IOException with remote hook id {} on repository {}: {}", webhookRemoteId, workspace.getSource(), e.getMessage());
            return false;
        } catch (InterruptedException ex) {
            log.error("Failed to delete webhook InterruptedException with remote hook id {} on repository {}: {}", webhookRemoteId, workspace.getSource(), ex.getMessage());
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The user's access level on the workspace project, inherited memberships included (GitLab's
     * members/all endpoint): 30 is Developer, 40 Maintainer, 50 Owner. Empty when GitLab could not be
     * asked, or the user is not a member, so a caller that gates on it can refuse.
     */
    public Optional<Integer> getProjectAccessLevel(Workspace workspace, String userId) {
        if (userId == null || !userId.matches("\\d+")) {
            log.warn("Not a GitLab user id, access level not checked: {}", userId);
            return Optional.empty();
        }
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String token = workspace.getVcs().getAccessToken();
            String projectId = getGitlabProjectId(ownerAndRepo, token, workspace.getVcs().getApiUrl());
            String apiUrl = workspace.getVcs().getApiUrl() + "/projects/" + projectId + "/members/all/" + userId;
            ResponseEntity<String> response = callGitlabApi(token, null, apiUrl, HttpMethod.GET);
            if (response == null || !response.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read the access level of user {} on workspace {}", userId, workspace.getName());
                return Optional.empty();
            }
            JsonNode accessLevel = objectMapper.readTree(response.getBody()).path("access_level");
            return accessLevel.isInt() ? Optional.of(accessLevel.asInt()) : Optional.empty();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Could not read the access level of user {} on workspace {}: {}", userId, workspace.getName(),
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Whether a merge request is approved under the project's approval rules (merge request approvals
     * API: {@code approved} with no {@code approvals_left}), with the head commit read after the
     * approvals. Reading the head second means a head that matches the comment's commit was also the
     * head when the approvals were read. It also needs an approval from someone other than the merge
     * request's author, even when no rule requires one, since GitLab lets authors approve their own
     * merge requests unless a rule prevents it. Empty when GitLab could not be asked, so a caller that
     * gates on it can refuse.
     *
     * <p>The approvals API does not say which commit each approval was given on, and without "Reset
     * approvals on push" (GitLab Premium) an approval survives a push. So an approval only counts when its
     * "approved this merge request" system note is newer than the merge request version of the current head,
     * whose time GitLab sets when the push is processed (unlike a commit date, which the author chooses).
     */
    public Optional<PullRequestApproval> getMergeRequestApproval(Workspace workspace, int mergeRequestIid) {
        if (mergeRequestIid <= 0) {
            return Optional.empty();
        }
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String token = workspace.getVcs().getAccessToken();
            String projectId = getGitlabProjectId(ownerAndRepo, token, workspace.getVcs().getApiUrl());
            String mergeRequestUrl = workspace.getVcs().getApiUrl() + "/projects/" + projectId + "/merge_requests/"
                    + mergeRequestIid;
            // The token goes with these requests: they must stay on the connection's API origin and path.
            String approvalsUrl = mergeRequestUrl + "/approvals";
            String notesUrl = mergeRequestUrl + "/notes?sort=desc&order_by=created_at&per_page=100";
            String versionsUrl = mergeRequestUrl + "/versions";
            if (!VcsApiUrlValidator.isAllowedForVcs(workspace.getVcs(), mergeRequestUrl)
                    || !VcsApiUrlValidator.isAllowedForVcs(workspace.getVcs(), approvalsUrl)
                    || !VcsApiUrlValidator.isAllowedForVcs(workspace.getVcs(), notesUrl)
                    || !VcsApiUrlValidator.isAllowedForVcs(workspace.getVcs(), versionsUrl)) {
                log.warn("Blocked GitLab merge request approvals request outside the configured VCS API URL");
                return Optional.empty();
            }

            ResponseEntity<String> approvalsResponse = callGitlabApi(token, null, approvalsUrl, HttpMethod.GET);
            if (approvalsResponse == null || !approvalsResponse.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read the approvals of merge request !{} on workspace {}", mergeRequestIid,
                        workspace.getName());
                return Optional.empty();
            }
            JsonNode approvals = objectMapper.readTree(approvalsResponse.getBody());
            if (!approvals.path("approved").isBoolean()) {
                log.error("Merge request !{} on workspace {} returned no approval state", mergeRequestIid,
                        workspace.getName());
                return Optional.empty();
            }
            Optional<Map<Long, Instant>> approvedAt = latestApprovalTimes(token, notesUrl);
            if (approvedAt.isEmpty()) {
                log.error("Could not read the approval notes of merge request !{} on workspace {}", mergeRequestIid,
                        workspace.getName());
                return Optional.empty();
            }

            ResponseEntity<String> mergeRequestResponse = callGitlabApi(token, null, mergeRequestUrl, HttpMethod.GET);
            if (mergeRequestResponse == null || !mergeRequestResponse.getStatusCode().is2xxSuccessful()) {
                log.error("Could not read merge request !{} on workspace {}", mergeRequestIid, workspace.getName());
                return Optional.empty();
            }
            JsonNode mergeRequest = objectMapper.readTree(mergeRequestResponse.getBody());
            String headSha = mergeRequest.path("sha").asText(null);
            JsonNode authorId = mergeRequest.path("author").path("id");
            if (!authorId.canConvertToLong()) {
                log.error("Merge request !{} on workspace {} returned no author", mergeRequestIid, workspace.getName());
                return Optional.empty();
            }

            Optional<Instant> headPushedAt = headPushedAt(token, versionsUrl, headSha);
            if (headPushedAt.isEmpty()) {
                log.error("Could not tell when the head of merge request !{} on workspace {} was pushed",
                        mergeRequestIid, workspace.getName());
                return Optional.empty();
            }

            boolean approvedByRules = approvals.path("approved").asBoolean()
                    && approvals.path("approvals_left").asInt(0) == 0;
            // The author's own approval does not count: without approval rules GitLab lets authors approve.
            // An approver without a user id (a deleted user, for example) cannot be told apart from the
            // author, so it does not count either.
            long otherApprovers = 0;
            long currentApprovals = 0;
            for (JsonNode approver : approvals.path("approved_by")) {
                JsonNode approverId = approver.path("user").path("id");
                if (approverId.canConvertToLong() && approverId.asLong() != authorId.asLong()) {
                    otherApprovers++;
                    // Only an approval given after the current head was pushed: without "Reset approvals on push"
                    // an approval of an earlier commit is still listed.
                    Instant at = approvedAt.get().get(approverId.asLong());
                    if (at != null && at.isAfter(headPushedAt.get())) {
                        currentApprovals++;
                    }
                }
            }
            // As many approvals given after the push as the merge request requires, so a stale approval cannot
            // make up the count. Stricter than GitLab when its rules let authors approve, never looser.
            int required = Math.max(1, approvals.path("approvals_required").asInt(0));
            boolean approved = approvedByRules && currentApprovals >= required;
            String decision;
            if (approved) {
                decision = "approved";
            } else if (!approvedByRules) {
                int approvalsLeft = approvals.path("approvals_left").asInt(0);
                decision = approvalsLeft > 0 ? approvalsLeft + " approval(s) left" : "not approved";
            } else if (approvals.path("approved_by").isEmpty()) {
                decision = "no approvals";
            } else if (otherApprovers == 0) {
                decision = "only approved by its author";
            } else if (currentApprovals == 0) {
                decision = PullRequestApproval.APPROVED_BEFORE_LATEST_PUSH;
            } else {
                decision = PullRequestApproval.freshApprovals(currentApprovals, required);
            }
            return Optional.of(new PullRequestApproval(approved, decision, headSha,
                    mergeRequest.path("state").asText(null)));
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Could not read the approvals of merge request !{} on workspace {}: {}", mergeRequestIid,
                    workspace.getName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * When each user last approved the merge request, from its "approved this merge request" system notes
     * (newest first, one page of 100). An approval older than that page is not found, so it does not count.
     */
    private Optional<Map<Long, Instant>> latestApprovalTimes(String token, String notesUrl) throws Exception {
        ResponseEntity<String> response = callGitlabApi(token, null, notesUrl, HttpMethod.GET);
        if (response == null || !response.getStatusCode().is2xxSuccessful()) {
            return Optional.empty();
        }
        JsonNode notes = objectMapper.readTree(response.getBody());
        if (!notes.isArray()) {
            return Optional.empty();
        }
        Map<Long, Instant> approvedAt = new HashMap<>();
        for (JsonNode note : notes) {
            JsonNode userId = note.path("author").path("id");
            if (note.path("system").asBoolean(false)
                    && APPROVAL_NOTE.equals(note.path("body").asText())
                    && userId.canConvertToLong()) {
                Instant at = parseInstant(note.path("created_at").asText(null));
                if (at != null) {
                    approvedAt.merge(userId.asLong(), at, (a, b) -> a.isAfter(b) ? a : b);
                }
            }
        }
        return Optional.of(approvedAt);
    }

    /** The system note GitLab adds when someone approves a merge request. */
    static final String APPROVAL_NOTE = "approved this merge request";

    /**
     * When GitLab created the merge request version of {@code headSha}: the time the push was processed.
     * Empty when it cannot be read or no version has that head.
     */
    private Optional<Instant> headPushedAt(String token, String versionsUrl, String headSha) throws Exception {
        if (headSha == null || headSha.isBlank()) {
            return Optional.empty();
        }
        ResponseEntity<String> response = callGitlabApi(token, null, versionsUrl, HttpMethod.GET);
        if (response == null || !response.getStatusCode().is2xxSuccessful()) {
            return Optional.empty();
        }
        JsonNode versions = objectMapper.readTree(response.getBody());
        Instant pushedAt = null;
        for (JsonNode version : versions) {
            if (headSha.equals(version.path("head_commit_sha").asText())) {
                Instant at = parseInstant(version.path("created_at").asText(null));
                // The same head can come back after a force push: the latest version is the one that counts.
                if (at != null && (pushedAt == null || at.isAfter(pushedAt))) {
                    pushedAt = at;
                }
            }
        }
        return Optional.ofNullable(pushedAt);
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.time.OffsetDateTime.parse(value).toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private ResponseEntity<String> callGitlabApi(String token, String body, String apiUrl, HttpMethod httpMethod) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/json");
        headers.set("Authorization", "Bearer " + token);
        headers.set("Content-Type", "application/json");

        ResponseEntity<String> response = makeApiRequest(headers, body, apiUrl, httpMethod);

        return response;
    }

    public String postMergeRequestNote(Job job, String markdownBody) {
        Workspace workspace = job.getWorkspace();
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String projectId = getGitlabProjectId(ownerAndRepo, workspace.getVcs().getAccessToken(), workspace.getVcs().getApiUrl());

            WebClient webClient = webClientBuilder
                    .clone()
                    .baseUrl(workspace.getVcs().getApiUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + workspace.getVcs().getAccessToken())
                    .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                    .build();

            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("body", markdownBody);

            String response = webClient.post()
                    .uri("/projects/{id}/merge_requests/{iid}/notes", projectId, job.getPrNumber())
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(timeout));

            if (response != null) {
                JsonNode node = objectMapper.readTree(response);
                String noteId = node.path("id").asText();
                log.info("MR note posted successfully on MR !{} in workspace {}", job.getPrNumber(), workspace.getName());
                return noteId;
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                log.error("Error posting MR note on MR !{} in workspace {}: {}", job.getPrNumber(), workspace.getName(), e.getMessage());
                Thread.currentThread().interrupt();
            }
            log.error("Error posting MR note on MR !{} in workspace {}", job.getPrNumber(), workspace.getName(), e);
        }
        return null;
    }

    public boolean updateMergeRequestNote(Job job, String noteId, String markdownBody) {
        Workspace workspace = job.getWorkspace();
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String projectId = getGitlabProjectId(ownerAndRepo, workspace.getVcs().getAccessToken(), workspace.getVcs().getApiUrl());

            WebClient webClient = webClientBuilder
                    .clone()
                    .baseUrl(workspace.getVcs().getApiUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + workspace.getVcs().getAccessToken())
                    .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                    .build();

            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("body", markdownBody);

            webClient.put()
                    .uri("/projects/{id}/merge_requests/{iid}/notes/{noteId}", projectId, job.getPrNumber(), noteId)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(timeout));

            log.info("MR note {} updated successfully on MR !{} in workspace {}", noteId, job.getPrNumber(), workspace.getName());
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Error updating MR note {} on MR !{} in workspace {}", noteId, job.getPrNumber(), workspace.getName(), e);
            return false;
        }
    }

    public void addNoteReaction(Workspace workspace, Number prNumber, String noteId, String emojiName) {
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(workspace.getSource());
            String projectId = getGitlabProjectId(ownerAndRepo, workspace.getVcs().getAccessToken(), workspace.getVcs().getApiUrl());

            WebClient webClient = webClientBuilder
                    .clone()
                    .baseUrl(workspace.getVcs().getApiUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + workspace.getVcs().getAccessToken())
                    .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                    .build();

            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("name", emojiName);

            webClient.post()
                    .uri("/projects/{id}/merge_requests/{iid}/notes/{noteId}/award_emoji", projectId, prNumber, noteId)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(timeout));

            log.info("Added {} award emoji to MR note {} in workspace {}", emojiName, noteId, workspace.getName());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Error adding award emoji to MR note {} in workspace {}", noteId, workspace.getName(), e);
        }
    }

    public void sendCommitStatus(Job job, String customContext, GitlabCommitStatus commitStatus, String description) {
        for (int attempt = 1; ; attempt++) {
            try {
                postCommitStatus(job, customContext, commitStatus, description);
                return;
            } catch (InterruptedException e) {
                log.error("Error sending commit status to GitLab", e);
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                if (attempt >= COMMIT_STATUS_ATTEMPTS || !isRetryable(e)) {
                    log.error("Error sending commit status to GitLab", e);
                    return;
                }
                log.warn("Sending commit status to GitLab for job {} failed on attempt {}, retrying: {}", job.getId(), attempt, e.getMessage());
                try {
                    Thread.sleep(COMMIT_STATUS_RETRY_DELAY.toMillis());
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    // A failed project lookup or a dropped connection is worth another try; a 4xx answers the same again.
    private static boolean isRetryable(Exception e) {
        if (e instanceof WebClientResponseException responseException) {
            return responseException.getStatusCode().is5xxServerError();
        }
        return e instanceof WebClientRequestException || e instanceof IOException;
    }

    private void postCommitStatus(Job job, String customContext, GitlabCommitStatus commitStatus, String description) throws IOException, InterruptedException {
        Workspace workspace = job.getWorkspace();
        String jobUrl = String.format("%s/organizations/%s/workspaces/%s/runs/%s", uiUrl,
                workspace.getOrganization().getId(), workspace.getId(), job.getId());
        String ownerAndRepos = extractOwnerAndRepoGitlab(workspace.getSource());

        String projectId = getGitlabProjectId(ownerAndRepos, job.getWorkspace().getVcs().getAccessToken(), job.getWorkspace().getVcs().getApiUrl());

        // Create WebClient instance
        WebClient webClient = webClientBuilder
                .clone()
                .baseUrl(job.getWorkspace().getVcs().getApiUrl())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .defaultHeader(HttpHeaders.ACCEPT, "application/json")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + job.getWorkspace().getVcs().getAccessToken())
                .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(timeout)))
                .build();

        // Create request body
        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("state", commitStatus.toString());
        requestBody.put("name", customContext);
        requestBody.put("target_url", jobUrl);
        requestBody.put("description", description != null ? description : "");

        // Send POST request
        String response = webClient.post()
                .uri("/projects/{id}/statuses/{sha}", projectId, job.getCommitId())
                .bodyValue(requestBody)
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(timeout));

        log.info("Commit status sent to GitLab: {}", response);
    }

    public void sendCommitStatus(Job job, JobStatus jobStatus, String runSummary) {
        Workspace workspace = job.getWorkspace();
        GitlabCommitStatus commitStatus = GitlabCommitStatus.pending;
        String commitStatusContext = "Terrakube - " + workspace.getOrganization().getName() + " - "
                + workspace.getName();

        // Determine the commit status based on jobStatus
        switch (jobStatus) {
            case completed:
                commitStatus = GitlabCommitStatus.success;
                break;
            case failed:
            case rejected:
            case cancelled:
                commitStatus = GitlabCommitStatus.failed;
                break;
            case unknown:
                commitStatus = GitlabCommitStatus.failed;
                break;
            default:
                break;
        }
        String commitStatusDescription = buildCommitStatusDescription(jobStatus, runSummary);
        sendCommitStatus(job, commitStatusContext, commitStatus, commitStatusDescription);
    }

    /**
     * Parses a GitLab webhook payload for the shared (v2) repository-level flow, mirroring
     * {@code GitHubWebhookService#parseGitHubPayload}. Unlike the per-workspace v1
     * {@link #processWebhook}, this does not perform any workspace-scoped API calls: merge
     * request/note events store the MR iid in {@code prFilesUrl} so that file changes can be
     * resolved later, per workspace, through {@link #fetchPrFileChanges}.
     */
    public WebhookResult parseGitLabPayload(String jsonPayload, Map<String, String> headers) {
        WebhookResult result = new WebhookResult();
        result.setBranch("");
        result.setVia(JobVia.GITLAB.getValue());
        result.setValid(true);
        try {
            JsonNode rootNode = objectMapper.readTree(jsonPayload);
            String event = rootNode.path("object_kind").asText();
            result.setEvent(event);

            switch (event) {
                case "push":
                    parsePushEvent(result, jsonPayload, rootNode);
                    break;
                case "merge_request":
                    parseMergeRequestEvent(result, jsonPayload, rootNode);
                    break;
                case "release":
                    handleReleaseEvent(result, jsonPayload);
                    break;
                case "note":
                    parseNoteEvent(result, rootNode);
                    break;
                case "tag_push":
                    result.setTag(rootNode.path("ref").asText().replaceFirst("^refs/tags/", ""));
                    result.setCreatedBy(rootNode.path("user_username").asText());
                    break;
                default:
                    result.setValid(false);
                    log.error("No valid gitlab event {}", event);
                    break;
            }
        } catch (Exception e) {
            log.error("Error parsing GitLab payload", e);
            result.setValid(false);
        }
        return result;
    }

    private void parsePushEvent(WebhookResult result, String jsonPayload, JsonNode rootNode) {
        String[] ref = rootNode.path("ref").asText().split("/");
        if (ref.length >= 3) {
            String[] extractedBranch = Arrays.copyOfRange(ref, 2, ref.length);
            result.setBranch(String.join("/", extractedBranch));
        }
        result.setCreatedBy(rootNode.path("user_username").asText());

        List<String> fileChanges = new ArrayList<>();
        try {
            GitlabWebhookModel gitlabWebhookModel = objectMapper.readValue(jsonPayload, GitlabWebhookModel.class);
            result.setCommit(gitlabWebhookModel.getCheckoutSha());
            if (gitlabWebhookModel.getCommits() != null) {
                gitlabWebhookModel.getCommits().forEach(commitData -> {
                    fileChanges.addAll(commitData.getAdded());
                    fileChanges.addAll(commitData.getModified());
                    fileChanges.addAll(commitData.getRemoved());
                });
            }
        } catch (JsonProcessingException e) {
            log.error("Error parsing GitLab push payload: {}", e.getMessage());
        }
        result.setFileChanges(fileChanges);
    }

    private void parseMergeRequestEvent(WebhookResult result, String jsonPayload, JsonNode rootNode) {
        try {
            GitlabMergeRequestModel mrModel = objectMapper.readValue(jsonPayload, GitlabMergeRequestModel.class);
            String action = mrModel.getObjectAttributes().getAction();

            if ("update".equals(action) && !isCodeChangeUpdate(rootNode)) {
                log.info("Ignoring GitLab MR update event with no source branch change (metadata-only update)");
                result.setValid(false);
                return;
            }

            if ("open".equals(action) || "update".equals(action) || "reopen".equals(action)) {
                result.setBranch(mrModel.getObjectAttributes().getSourceBranch());
                result.setBaseBranch(mrModel.getObjectAttributes().getTargetBranch());
                result.setCreatedBy("system");
                result.setPrNumber(mrModel.getObjectAttributes().getIid());
                if (mrModel.getObjectAttributes().getLastCommit() != null) {
                    result.setCommit(mrModel.getObjectAttributes().getLastCommit().getId());
                }
                // Defer file-change resolution to fetchPrFileChanges (per workspace), mirroring
                // GitHub's prFilesUrl mechanism. The MR iid is the marker used to fetch the diff.
                if (mrModel.getObjectAttributes().getIid() != null) {
                    result.setPrFilesUrl(mrModel.getObjectAttributes().getIid().toString());
                }
            } else {
                result.setValid(false);
                log.info("Merge request action '{}' not supported for shared webhook", action);
            }
        } catch (JsonProcessingException e) {
            log.error("Error parsing merge request event payload: {}", e.getMessage());
            result.setValid(false);
        }
    }

    private void parseNoteEvent(WebhookResult result, JsonNode rootNode) {
        JsonNode noteNode = rootNode.path("object_attributes");
        if (!"MergeRequest".equals(noteNode.path("noteable_type").asText())) {
            result.setValid(false);
            return;
        }

        String commentBody = noteNode.path("note").asText().trim();
        String command = parseTerrakubeCommand(commentBody);
        if (command == null) {
            result.setValid(false);
            return;
        }

        result.setPrComment(true);
        result.setCommentBody(commentBody);
        result.setCommentCommand(command);
        result.setCommentId(noteNode.path("id").asText());
        result.setCreatedBy(rootNode.path("user").path("username").asText());
        result.setCommentAuthorId(rootNode.path("user").path("id").asText(""));

        JsonNode mrNode = rootNode.path("merge_request");
        if (mrNode.isMissingNode() || !mrNode.has("iid")) {
            result.setValid(false);
            return;
        }
        result.setBranch(mrNode.path("source_branch").asText());
        result.setBaseBranch(mrNode.path(FIELD_TARGET_BRANCH).asText(null));
        result.setPrNumber(mrNode.path("iid").asInt());
        if (mrNode.has("last_commit")) {
            result.setCommit(mrNode.path("last_commit").path("id").asText());
        }
        result.setPrFilesUrl(String.valueOf(mrNode.path("iid").asInt()));
    }

    /**
     * Resolves the changed files of a GitLab merge request for the shared (v2) flow. The
     * {@code mergeRequestIid} is the marker stored in {@code WebhookResult.prFilesUrl} by
     * {@link #parseGitLabPayload}. Kept signature-compatible with
     * {@code GitHubWebhookService#fetchPrFileChanges} so {@code RepoWebhookService} can dispatch
     * uniformly.
     */
    public List<String> fetchPrFileChanges(Vcs vcs, String source, String mergeRequestIid) {
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(source);
            String projectId = getGitlabProjectId(ownerAndRepo, vcs.getAccessToken(), vcs.getApiUrl());
            return getFileChanges(mergeRequestIid, projectId, vcs.getAccessToken(), vcs.getApiUrl());
        } catch (IOException e) {
            log.error("Error fetching GitLab MR file changes for MR {}: {}", mergeRequestIid, e.getMessage());
        } catch (InterruptedException e) {
            log.error("Interrupted fetching GitLab MR file changes for MR {}: {}", mergeRequestIid, e.getMessage());
            Thread.currentThread().interrupt();
        }
        return new ArrayList<>();
    }

    /**
     * Creates or updates the single shared GitLab webhook for a repository, mirroring
     * {@code GitHubWebhookService#createOrUpdateRepoWebhook}. The aggregated {@code eventTypes}
     * (across every migrated workspace sharing this repository) decide which GitLab event flags
     * are enabled.
     */
    public String createOrUpdateRepoWebhook(RepoWebhook repoWebhook, Set<WebhookEventType> eventTypes,
            boolean hasPrWorkflow, boolean tagEvents) {
        String remoteHookId = repoWebhook.getRemoteHookId();
        Vcs vcs = repoWebhook.getVcs();
        String token = vcs.getAccessToken();
        String ownerAndRepo = extractOwnerAndRepoGitlab(repoWebhook.getRepositoryUrl());
        String webhookUrl = String.format("%s/webhook/v2/%s", webhookBaseUrl, repoWebhook.getId().toString());

        boolean pushEvents = eventTypes.contains(WebhookEventType.PUSH);
        boolean mergeRequestsEvents = eventTypes.contains(WebhookEventType.PULL_REQUEST);
        boolean releasesEvents = eventTypes.contains(WebhookEventType.RELEASE);
        // WebhookEventType.PR_COMMENT is never actually stored on a WebhookEvent row, so eventTypes
        // never contains it - hasPrWorkflow is the real signal for note events.
        boolean noteEvents = hasPrWorkflow;

        Map<String, Object> hookPayload = new LinkedHashMap<>();
        hookPayload.put("url", webhookUrl);
        hookPayload.put("push_events", pushEvents);
        hookPayload.put("merge_requests_events", mergeRequestsEvents);
        hookPayload.put("releases_events", releasesEvents);
        hookPayload.put("note_events", noteEvents);
        hookPayload.put("tag_push_events", tagEvents);
        hookPayload.put("enable_ssl_verification", false);
        String secret = repoWebhook.getWebhookSecret();
        if (webhookSigningTokenEnabled && secret != null && secret.startsWith("whsec_")) {
            hookPayload.put("signing_token", secret);
        } else {
            hookPayload.put("token", secret);
        }
        String body;
        try {
            body = objectMapper.writeValueAsString(hookPayload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize GitLab webhook payload", e);
        }

        String projectId;
        try {
            projectId = getGitlabProjectId(ownerAndRepo, token, vcs.getApiUrl());
        } catch (IOException e) {
            log.error("Error resolving GitLab project id for {}: {}", ownerAndRepo, e.getMessage());
            throw new IllegalStateException("Could not resolve the GitLab project of " + repoWebhook.getRepositoryUrl(), e);
        } catch (InterruptedException e) {
            log.error("Interrupted resolving GitLab project id for {}: {}", ownerAndRepo, e.getMessage());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted resolving the GitLab project of " + repoWebhook.getRepositoryUrl(), e);
        }

        if (remoteHookId != null && !remoteHookId.isEmpty()) {
            String apiUrl = vcs.getApiUrl() + "/projects/" + projectId + "/hooks/" + remoteHookId;
            try {
                ResponseEntity<String> updated = callGitlabApi(token, body, apiUrl, HttpMethod.PUT);
                log.info("GitLab repo webhook updated with status {} and id {}",
                        updated != null ? updated.getStatusCode() : "no response", remoteHookId);
                return remoteHookId;
            } catch (HttpClientErrorException.NotFound _) {
                // The hook was deleted on GitLab. Keeping the stored id would fail every later sync with the
                // same 404, so register it again. If the project is not reachable, the create fails too and
                // that error is raised for the caller to report.
                log.warn("GitLab repo webhook {} of {} no longer exists, creating it again",
                        remoteHookId, repoWebhook.getRepositoryUrl());
                remoteHookId = null;
            }
        }

        ResponseEntity<String> response = callGitlabApi(token, body, vcs.getApiUrl() + "/projects/" + projectId + "/hooks", HttpMethod.POST);
        if (response != null && response.getStatusCode().value() == 201) {
            try {
                JsonNode rootNode = objectMapper.readTree(response.getBody());
                remoteHookId = rootNode.path("id").asText();
            } catch (Exception e) {
                log.error("Error parsing JSON response", e);
            }
            log.info("GitLab repo webhook created successfully with id {}", remoteHookId);
        }
        if (remoteHookId == null || remoteHookId.isBlank()) {
            throw new IllegalStateException("The GitLab repository webhook of " + repoWebhook.getRepositoryUrl()
                    + " was not created (" + (response == null ? "no response" : "no id returned") + ")");
        }

        return remoteHookId;
    }

    /**
     * Deletes the shared GitLab webhook of an orphaned repository, mirroring
     * {@code GitHubWebhookService#deleteRepoWebhook}.
     */
    public void deleteRepoWebhook(RepoWebhook repoWebhook) {
        if (repoWebhook.getRemoteHookId() == null || repoWebhook.getRemoteHookId().isEmpty()) {
            log.warn("No remote hook id found for repo webhook {}, skipping deletion", repoWebhook.getId());
            return;
        }
        Vcs vcs = repoWebhook.getVcs();
        try {
            String ownerAndRepo = extractOwnerAndRepoGitlab(repoWebhook.getRepositoryUrl());
            String projectId = getGitlabProjectId(ownerAndRepo, vcs.getAccessToken(), vcs.getApiUrl());
            String apiUrl = vcs.getApiUrl() + "/projects/" + projectId + "/hooks/" + repoWebhook.getRemoteHookId();

            ResponseEntity<String> response = callGitlabApi(vcs.getAccessToken(), "", apiUrl, HttpMethod.DELETE);
            if (response != null && response.getStatusCode().value() == 204) {
                log.info("Repo webhook with remote hook id {} deleted successfully", repoWebhook.getRemoteHookId());
            } else {
                log.warn("Failed to delete repo webhook with remote hook id {}, message {}",
                        repoWebhook.getRemoteHookId(), response != null ? response.getBody() : "no response");
            }
        } catch (IOException e) {
            log.error("Failed to delete repo webhook with remote hook id {}: {}",
                    repoWebhook.getRemoteHookId(), e.getMessage());
        } catch (InterruptedException e) {
            log.error("Interrupted deleting repo webhook with remote hook id {}: {}",
                    repoWebhook.getRemoteHookId(), e.getMessage());
            Thread.currentThread().interrupt();
        }
    }
}
