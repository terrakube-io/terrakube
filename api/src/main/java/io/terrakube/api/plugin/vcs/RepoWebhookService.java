package io.terrakube.api.plugin.vcs;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.terrakube.api.plugin.execution.JobBranchPolicyException;
import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.security.audit.AuditActorContext;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.RepoWebhookRepository;
import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class RepoWebhookService {

    private static final String STANDARD_WEBHOOK_SECRET_PREFIX = "whsec_";
    private static final String STANDARD_WEBHOOK_SIGNATURE_VERSION = "v1,";
    private static final int STANDARD_WEBHOOK_SECRET_BYTES = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    RepoWebhookRepository repoWebhookRepository;
    WorkspaceRepository workspaceRepository;
    WebhookEventRepository webhookEventRepository;
    GitHubWebhookService gitHubWebhookService;
    GitLabWebhookService gitLabWebhookService;
    AzDevOpsWebhookService azDevOpsWebhookService;
    BitBucketWebhookService bitBucketWebhookService;
    JobRepository jobRepository;
    JobCreationWriter jobCreationWriter;
    ScheduleJobService scheduleJobService;
    PrCommentService prCommentService;
    RepoWebhookDeliveryTransactions repoWebhookDeliveryTransactions;
    ObjectMapper objectMapper;
    Executor workspaceFanoutExecutor;
    WorkspaceBranchPolicy workspaceBranchPolicy;
    WebhookProperties webhookProperties;
    ModuleRefreshTransactions moduleRefreshTransactions;
    ModuleRefreshProperties moduleRefreshProperties;
    PrApplyAuthorizationService prApplyAuthorizationService;
    private final boolean gitlabWebhookSigningToken;

    public RepoWebhookService(
            RepoWebhookRepository repoWebhookRepository,
            WorkspaceRepository workspaceRepository,
            WebhookEventRepository webhookEventRepository,
            GitHubWebhookService gitHubWebhookService,
            GitLabWebhookService gitLabWebhookService,
            AzDevOpsWebhookService azDevOpsWebhookService,
            BitBucketWebhookService bitBucketWebhookService,
            JobRepository jobRepository,
            JobCreationWriter jobCreationWriter,
            ScheduleJobService scheduleJobService,
            PrCommentService prCommentService,
            RepoWebhookDeliveryTransactions repoWebhookDeliveryTransactions,
            ObjectMapper objectMapper,
            Executor workspaceFanoutExecutor,
            WorkspaceBranchPolicy workspaceBranchPolicy,
            WebhookProperties webhookProperties,
            ModuleRefreshTransactions moduleRefreshTransactions,
            ModuleRefreshProperties moduleRefreshProperties,
            PrApplyAuthorizationService prApplyAuthorizationService) {
        this(repoWebhookRepository, workspaceRepository, webhookEventRepository, gitHubWebhookService,
                gitLabWebhookService, azDevOpsWebhookService, bitBucketWebhookService, jobRepository,
                jobCreationWriter, scheduleJobService, prCommentService, repoWebhookDeliveryTransactions,
                objectMapper, workspaceFanoutExecutor, workspaceBranchPolicy, webhookProperties,
                moduleRefreshTransactions, moduleRefreshProperties, prApplyAuthorizationService, true);
    }

    @Autowired
    public RepoWebhookService(
            RepoWebhookRepository repoWebhookRepository,
            WorkspaceRepository workspaceRepository,
            WebhookEventRepository webhookEventRepository,
            GitHubWebhookService gitHubWebhookService,
            GitLabWebhookService gitLabWebhookService,
            AzDevOpsWebhookService azDevOpsWebhookService,
            BitBucketWebhookService bitBucketWebhookService,
            JobRepository jobRepository,
            JobCreationWriter jobCreationWriter,
            ScheduleJobService scheduleJobService,
            PrCommentService prCommentService,
            RepoWebhookDeliveryTransactions repoWebhookDeliveryTransactions,
            ObjectMapper objectMapper,
            Executor workspaceFanoutExecutor,
            WorkspaceBranchPolicy workspaceBranchPolicy,
            WebhookProperties webhookProperties,
            ModuleRefreshTransactions moduleRefreshTransactions,
            ModuleRefreshProperties moduleRefreshProperties,
            PrApplyAuthorizationService prApplyAuthorizationService,
            @Value("${io.terrakube.vcs.gitlab.webhook-signing-token:true}") boolean gitlabWebhookSigningToken) {
        this.repoWebhookRepository = repoWebhookRepository;
        this.workspaceRepository = workspaceRepository;
        this.webhookEventRepository = webhookEventRepository;
        this.gitHubWebhookService = gitHubWebhookService;
        this.gitLabWebhookService = gitLabWebhookService;
        this.azDevOpsWebhookService = azDevOpsWebhookService;
        this.bitBucketWebhookService = bitBucketWebhookService;
        this.jobRepository = jobRepository;
        this.jobCreationWriter = jobCreationWriter;
        this.scheduleJobService = scheduleJobService;
        this.prCommentService = prCommentService;
        this.repoWebhookDeliveryTransactions = repoWebhookDeliveryTransactions;
        this.objectMapper = objectMapper;
        this.workspaceFanoutExecutor = workspaceFanoutExecutor;
        this.workspaceBranchPolicy = workspaceBranchPolicy;
        this.webhookProperties = webhookProperties;
        this.moduleRefreshTransactions = moduleRefreshTransactions;
        this.moduleRefreshProperties = moduleRefreshProperties;
        this.prApplyAuthorizationService = prApplyAuthorizationService;
        this.gitlabWebhookSigningToken = gitlabWebhookSigningToken;
    }

    private boolean isGitLab(RepoWebhook repoWebhook) {
        return repoWebhook.getVcs() != null && repoWebhook.getVcs().getVcsType() == VcsType.GITLAB;
    }

    private boolean isGitLab(Workspace workspace) {
        return workspace.getVcs() != null && workspace.getVcs().getVcsType() == VcsType.GITLAB;
    }

    private boolean isAzureDevOps(RepoWebhook repoWebhook) {
        return repoWebhook.getVcs() != null
                && (repoWebhook.getVcs().getVcsType() == VcsType.AZURE_SP_MI
                        || repoWebhook.getVcs().getVcsType() == VcsType.AZURE_DEVOPS);
    }

    private boolean isAzureDevOps(Workspace workspace) {
        return workspace.getVcs() != null
                && (workspace.getVcs().getVcsType() == VcsType.AZURE_SP_MI
                        || workspace.getVcs().getVcsType() == VcsType.AZURE_DEVOPS);
    }

    private boolean isBitBucket(RepoWebhook repoWebhook) {
        return repoWebhook.getVcs() != null && repoWebhook.getVcs().getVcsType() == VcsType.BITBUCKET;
    }

    private boolean isBitBucket(Workspace workspace) {
        return workspace.getVcs() != null && workspace.getVcs().getVcsType() == VcsType.BITBUCKET;
    }

    // Callers reach this exclusively through RepoWebhookSyncJob, which is
    // @DisallowConcurrentExecution and keyed by a hash of the normalized
    // repository URL — Quartz (cluster mode, JDBC job store) guarantees at
    // most one execution of that job per URL, cluster-wide, so at most one
    // caller ever reaches this find-or-create for a given URL at a time.
    // The catch below is a defense-in-depth fallback (e.g. if this is ever
    // called from somewhere outside that serialized path), not the primary
    // safety mechanism.
    @Transactional
    public RepoWebhook getOrCreateRepoWebhook(Workspace workspace) {
        return getOrCreateRepoWebhook(workspace.getSource(), workspace.getVcs());
    }

    /** @param vcs the connection a new row registers the webhook with */
    @Transactional
    public RepoWebhook getOrCreateRepoWebhook(String source, Vcs vcs) {
        String normalizedUrl = RepoUrlNormalizer.normalize(source);
        return repoWebhookRepository.findByRepositoryUrl(normalizedUrl)
                .orElseGet(() -> {
                    try {
                        RepoWebhook repoWebhook = new RepoWebhook();
                        repoWebhook.setRepositoryUrl(normalizedUrl);
                        repoWebhook.setWebhookSecret(generateWebhookSecret(vcs));
                        repoWebhook.setVcs(vcs);
                        // saveAndFlush forces the INSERT to happen here,
                        // inside this try block, instead of being silently
                        // queued until the transaction commits — a plain
                        // save() would let a real conflict surface long
                        // after this catch block is out of scope.
                        return repoWebhookRepository.saveAndFlush(repoWebhook);
                    } catch (DataIntegrityViolationException e) {
                        return repoWebhookRepository.findByRepositoryUrl(normalizedUrl)
                                .orElseThrow(() -> new IllegalStateException(
                                        "Failed to create or find RepoWebhook for " + normalizedUrl, e));
                    }
                });
    }

    @Transactional
    public void createOrUpdateSharedWebhook(RepoWebhook repoWebhook) {
        List<Workspace> workspaces = workspaceRepository
                .findByNormalizedSourceWithMigratedWebhook(repoWebhook.getRepositoryUrl());

        Set<WebhookEventType> eventTypes = new HashSet<>();
        boolean hasPrWorkflow = false;
        for (Workspace ws : workspaces) {
            if (ws.getWebhook() != null && ws.getWebhook().getEvents() != null) {
                for (WebhookEvent event : ws.getWebhook().getEvents()) {
                    eventTypes.add(event.getEvent());
                    hasPrWorkflow = hasPrWorkflow || event.isPrWorkflowEnabled();
                }
            }
        }

        boolean tagEvents = modulesUseWebhook(repoWebhook);
        if (eventTypes.isEmpty() && !tagEvents) {
            log.warn("No webhook event types found for repo webhook {}", repoWebhook.getId());
            return;
        }

        String remoteHookId;
        if (isAzureDevOps(repoWebhook)) {
            remoteHookId = azDevOpsWebhookService.createOrUpdateRepoWebhook(repoWebhook, eventTypes, tagEvents);
        } else if (isGitLab(repoWebhook)) {
            remoteHookId = gitLabWebhookService.createOrUpdateRepoWebhook(repoWebhook, eventTypes, hasPrWorkflow,
                    tagEvents);
        } else if (isBitBucket(repoWebhook)) {
            remoteHookId = bitBucketWebhookService.createOrUpdateRepoWebhook(repoWebhook, eventTypes, hasPrWorkflow,
                    tagEvents);
        } else {
            remoteHookId = gitHubWebhookService.createOrUpdateRepoWebhook(repoWebhook, eventTypes, hasPrWorkflow,
                    tagEvents);
        }
        repoWebhook.setRemoteHookId(remoteHookId);
        repoWebhookRepository.save(repoWebhook);
    }

    @Transactional
    public void cleanupIfOrphan(RepoWebhook repoWebhook) {
        List<Workspace> workspaces = workspaceRepository
                .findByNormalizedSourceWithMigratedWebhook(repoWebhook.getRepositoryUrl());

        if (workspaces.isEmpty() && !modulesUseWebhook(repoWebhook)) {
            if (isAzureDevOps(repoWebhook)) {
                azDevOpsWebhookService.deleteRepoWebhook(repoWebhook);
            } else if (isGitLab(repoWebhook)) {
                gitLabWebhookService.deleteRepoWebhook(repoWebhook);
            } else if (isBitBucket(repoWebhook)) {
                bitBucketWebhookService.deleteRepoWebhook(repoWebhook);
            } else {
                gitHubWebhookService.deleteRepoWebhook(repoWebhook);
            }
            repoWebhookRepository.delete(repoWebhook);
            log.info("Deleted orphan repo webhook {} for {}", repoWebhook.getId(), repoWebhook.getRepositoryUrl());
        } else {
            createOrUpdateSharedWebhook(repoWebhook);
        }
    }

    // Modules take part in the shared webhook only when module webhooks are enabled; receiving tags does not
    // depend on it.
    private boolean modulesUseWebhook(RepoWebhook repoWebhook) {
        return moduleRefreshProperties.getWebhook().isEnabled()
                && !moduleRefreshTransactions.findWebhookEligibleBySource(repoWebhook.getRepositoryUrl()).isEmpty();
    }

    // @Transactional so repoWebhook.getVcs() (lazily loaded, accessed below by isGitLab/isAzureDevOps
    // for every provider) has an open session to load through - without it, findById()'s own
    // implicit per-call transaction closes before this method body runs, leaving vcs an
    // uninitialized proxy and throwing LazyInitializationException on every delivery. This is safe
    // for the immediate-dispatch ordering: a Spring transactional proxy commits the transaction
    // (including repoWebhookDeliveryTransactions.enqueue()'s nested, REQUIRED-propagation insert)
    // before returning control to the caller, so by the time WebHookController receives the
    // deliveryId and calls dispatchAsync, the enqueue is already committed and visible.
    @Transactional
    public UUID acceptV2Webhook(String repoWebhookId, String jsonPayload, Map<String, String> headers) {
        // HTTP header names are case-insensitive; downstream verification looks them up in lowercase.
        headers = WebhookHeaders.caseInsensitive(headers);
        RepoWebhook repoWebhook = repoWebhookRepository.findById(UUID.fromString(repoWebhookId))
                .orElseThrow(() -> new IllegalArgumentException("Repo webhook not found: " + repoWebhookId));

        boolean gitlab = isGitLab(repoWebhook);
        boolean azureDevOps = isAzureDevOps(repoWebhook);
        boolean bitbucket = isBitBucket(repoWebhook);
        if (azureDevOps) {
            if (!verifyAzDevOpsToken(headers, repoWebhook.getWebhookSecret())) {
                log.error("Token verification failed for repo webhook {}", repoWebhookId);
                throw new SecurityException("Azure DevOps token verification failed");
            }
        } else if (gitlab) {
            String secret = repoWebhook.getWebhookSecret();
            boolean useStandardWebhooks = (secret != null && secret.startsWith(STANDARD_WEBHOOK_SECRET_PREFIX))
                    || headers.containsKey("webhook-signature");
            if (useStandardWebhooks) {
                if (!verifyStandardWebhookSignature(headers, secret, jsonPayload)) {
                    log.error("Standard webhook signature verification failed for repo webhook {}", repoWebhookId);
                    throw new SecurityException("GitLab standard webhook signature verification failed");
                }
            } else if (!verifyGitlabToken(headers, secret)) {
                log.error("Token verification failed for repo webhook {}", repoWebhookId);
                throw new SecurityException("GitLab token verification failed");
            }
        } else if (bitbucket) {
            if (!verifyHmacSignature(headers, "x-hub-signature", repoWebhook.getWebhookSecret(), jsonPayload)) {
                log.error("Signature verification failed for repo webhook {}", repoWebhookId);
                throw new SecurityException("Bitbucket HMAC signature verification failed");
            }
        } else if (!verifyHmacSignature(headers, "x-hub-signature-256", repoWebhook.getWebhookSecret(), jsonPayload)) {
            log.error("Signature verification failed for repo webhook {}", repoWebhookId);
            throw new SecurityException("HMAC signature verification failed");
        }

        String headersJson;
        try {
            headersJson = objectMapper.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize webhook headers", e);
        }
        return repoWebhookDeliveryTransactions.enqueue(repoWebhook, jsonPayload, headersJson);
    }

    public void processClaimedDelivery(RepoWebhook repoWebhook, String jsonPayload, Map<String, String> headers) {
        headers = WebhookHeaders.caseInsensitive(headers);
        boolean azureDevOps = isAzureDevOps(repoWebhook);
        boolean gitlab = isGitLab(repoWebhook);
        boolean bitbucket = isBitBucket(repoWebhook);

        List<WebhookResult> webhookResults;
        if (azureDevOps) {
            webhookResults = List.of(azDevOpsWebhookService.parseAzDevOpsPayload(jsonPayload, headers));
        } else if (gitlab) {
            webhookResults = List.of(gitLabWebhookService.parseGitLabPayload(jsonPayload, headers));
        } else if (bitbucket) {
            webhookResults = bitBucketWebhookService.parseBitBucketPayloads(jsonPayload, headers);
        } else {
            webhookResults = List.of(gitHubWebhookService.parseGitHubPayload(jsonPayload, headers));
        }

        if (webhookResults.isEmpty()) {
            log.debug("No actionable events in webhook delivery for repo webhook {}", repoWebhook.getId());
            return;
        }

        String normalizedUrl = repoWebhook.getRepositoryUrl();
        List<WebhookResult> actionableResults = new java.util.ArrayList<>();
        for (WebhookResult webhookResult : webhookResults) {
            if (webhookResult.getEvent() != null && webhookResult.getEvent().equals("ping")) {
                log.info("Received ping for repo webhook {}", repoWebhook.getId());
                continue;
            }
            if (!webhookResult.isValid()) {
                log.warn("Invalid webhook result for repo webhook {}", repoWebhook.getId());
                continue;
            }
            if (webhookResult.getTag() != null) {
                moduleRefreshTransactions.markDueBySource(normalizedUrl, webhookResult.getTag());
            }
            if (!webhookResult.isModuleOnly()) {
                actionableResults.add(webhookResult);
            }
        }

        if (actionableResults.isEmpty()) {
            return;
        }

        for (WebhookResult webhookResult : actionableResults) {
            prepareRepoLevelWebhookContext(repoWebhook, normalizedUrl, azureDevOps, gitlab, bitbucket, webhookResult);
        }

        List<Workspace> workspaces = workspaceRepository
                .findByNormalizedSourceWithMigratedWebhook(normalizedUrl);

        for (WebhookResult webhookResult : actionableResults) {
            try {
                fanOutWorkspaces(normalizedUrl, workspaces, webhookResult);
            } catch (Exception e) {
                log.error("Error fanning out v2 webhook for repo {}: {}", normalizedUrl, e.getMessage(), e);
            }
        }
    }

    private void prepareRepoLevelWebhookContext(RepoWebhook repoWebhook, String normalizedUrl,
            boolean azureDevOps, boolean gitlab, boolean bitbucket, WebhookResult webhookResult) {
        // GitHub/GitLab PR file changes are a repo-level fact (which files a PR touched doesn't
        // depend on whose credentials asked), but processWorkspaceWebhook used to fetch them fresh
        // per workspace - on a shared webhook with N workspaces, that's N redundant paginated API
        // calls for the exact same answer. Fetch once here with the repo webhook's own Vcs and let
        // every workspace below reuse it; processWorkspaceWebhook still fetches per-workspace as a
        // fallback if this didn't populate anything (no repo-level Vcs, or the fetch came back
        // empty - which also covers a repo-level credential that can't read this PR, so a workspace
        // with its own working credentials still gets a chance). Azure DevOps is deliberately
        // excluded: per-workspace credentials there aren't just a fallback, see the comment in
        // processWorkspaceWebhook.
        if (!azureDevOps && webhookResult.getPrFilesUrl() != null && repoWebhook.getVcs() != null) {
            List<String> prFiles;
            if (gitlab) {
                prFiles = gitLabWebhookService.fetchPrFileChanges(repoWebhook.getVcs(), normalizedUrl,
                        webhookResult.getPrFilesUrl());
            } else if (bitbucket) {
                prFiles = bitBucketWebhookService.fetchDiffFileChanges(repoWebhook.getVcs(),
                        webhookResult.getPrFilesUrl());
            } else {
                prFiles = gitHubWebhookService.fetchPrFileChanges(repoWebhook.getVcs(), normalizedUrl,
                        webhookResult.getPrFilesUrl());
            }
            webhookResult.setFileChanges(prFiles);
        }

        if (azureDevOps && webhookProperties.isPrBaseBranchFilter()
                && webhookResult.isPullRequestOrComment()
                && (webhookResult.getBaseBranch() == null || webhookResult.getBaseBranch().isBlank())
                && webhookResult.getPrNumber() != null
                && repoWebhook.getVcs() != null) {
            String targetBranch = azDevOpsWebhookService.fetchPrTargetBranch(
                    repoWebhook.getVcs(), repoWebhook.getRepositoryUrl(), webhookResult.getPrNumber().intValue());
            if (targetBranch != null) {
                webhookResult.setBaseBranch(targetBranch);
            }
        }

        if (webhookProperties.isPrBaseBranchFilter() && webhookResult.isPullRequestOrComment()
                && webhookResult.getPrDetailsUrl() == null
                && (webhookResult.getBaseBranch() == null || webhookResult.getBaseBranch().isBlank())) {
            log.warn("PR webhook delivery for repository {} has no target branch (baseBranch); workspaces will fail closed and skip speculative plans", normalizedUrl);
        }
    }

    private void fanOutWorkspaces(String normalizedUrl, List<Workspace> workspaces, WebhookResult webhookResult) {
        log.info("Processing v2 webhook for {} workspaces on repo {}", workspaces.size(), normalizedUrl);

        // Bounded concurrency (workspaceFanoutExecutor, default 4 - see WorkspaceFanoutExecutorConfig)
        // instead of a fully serial loop: a shared webhook with 35+ workspaces no longer processes
        // them one at a time, but also can't open unbounded concurrent DB/VCS/executor connections.
        // join() blocks until every workspace has been attempted (successfully or not - each
        // failure is caught and logged individually below, same as before), so the caller
        // (RepoWebhookDispatchService.attemptDelivery) only records this delivery PROCESSED once
        // every workspace item has actually been accepted.
        List<CompletableFuture<Void>> tasks = workspaces.stream()
                .map(workspace -> CompletableFuture.runAsync(() -> {
                    try {
                        processWorkspaceWebhook(workspace, webhookResult.copy());
                    } catch (Exception e) {
                        log.error("Error processing v2 webhook for workspace {}: {}", workspace.getName(),
                                e.getMessage(), e);
                    }
                }, workspaceFanoutExecutor))
                .toList();
        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).join();
    }

    private void processWorkspaceWebhook(Workspace workspace, WebhookResult webhookResult) {
        if (workspace.getWebhook() == null) {
            log.warn("Workspace {} has no webhook despite being returned by migrated query", workspace.getName());
            return;
        }

        if (webhookResult.getPrDetailsUrl() != null && webhookResult.getCommit() == null) {
            if (workspace.getVcs() == null) {
                log.warn("Workspace {} has no VCS, cannot resolve PR comment details", workspace.getName());
                return;
            }
            boolean resolved = gitHubWebhookService.resolvePrDetails(workspace.getVcs(), workspace.getSource(),
                    webhookResult.getPrDetailsUrl(), webhookResult);
            if (!resolved) {
                log.warn("Failed to resolve PR comment details for workspace {}, skipping", workspace.getName());
                return;
            }
        }

        String azRepoId = null;
        if (isAzureDevOps(workspace) && workspace.getVcs() != null) {
            if (webhookProperties.isPrBaseBranchFilter() && webhookResult.isPullRequestOrComment()
                    && (webhookResult.getBaseBranch() == null || webhookResult.getBaseBranch().isBlank())
                    && webhookResult.getPrNumber() != null) {
                azRepoId = azDevOpsWebhookService.resolveRepositoryId(workspace.getVcs(), workspace.getSource());
                if (azRepoId != null) {
                    String targetBranch = azDevOpsWebhookService.fetchPrTargetBranch(
                            workspace.getVcs(), workspace.getSource(), azRepoId, webhookResult.getPrNumber().intValue());
                    if (targetBranch != null) {
                        webhookResult.setBaseBranch(targetBranch);
                    }
                }
            }
        }

        if (!WebhookEventMatcher.shouldProcessPullRequest(workspace, webhookResult,
                webhookProperties.isPrBaseBranchFilter())) {
            return;
        }

        // Azure DevOps: file changes require per-workspace API calls (push payloads
        // don't include changed files, and PR changes need workspace VCS credentials).
        if (isAzureDevOps(workspace) && workspace.getVcs() != null) {
            String normalizedEvent = webhookResult.getNormalizedEvent();
            if ("push".equals(normalizedEvent) && !webhookResult.isRelease() && webhookResult.getRawPayload() != null) {
                webhookResult.setFileChanges(
                        azDevOpsWebhookService.fetchPushFileChanges(
                                workspace.getVcs(), workspace.getSource(), webhookResult.getRawPayload()));
            } else if ("pull_request".equals(normalizedEvent) && webhookResult.getPrNumber() != null) {
                if (azRepoId != null && !azRepoId.isBlank()) {
                    webhookResult.setFileChanges(
                            azDevOpsWebhookService.fetchPrFileChanges(
                                    workspace.getVcs(), workspace.getSource(), azRepoId, webhookResult.getPrNumber().intValue()));
                } else {
                    webhookResult.setFileChanges(
                            azDevOpsWebhookService.fetchPrFileChanges(
                                    workspace.getVcs(), workspace.getSource(), webhookResult.getPrNumber().intValue()));
                }
            }
        } else if (webhookResult.getPrFilesUrl() != null
                && (webhookResult.getFileChanges() == null || webhookResult.getFileChanges().isEmpty())) {
            // Fallback only: processClaimedDelivery already tried this once, repo-wide, with the
            // repo webhook's own Vcs. Reaching here means that either didn't run (no repo-level
            // Vcs) or came back empty - which could genuinely be a zero-file-change PR, or could be
            // the repo-level credential lacking access while this workspace's own credential works,
            // so it's still worth this workspace trying with its own Vcs.
            if (workspace.getVcs() != null) {
                List<String> prFiles;
                if (isGitLab(workspace)) {
                    prFiles = gitLabWebhookService.fetchPrFileChanges(
                            workspace.getVcs(), workspace.getSource(), webhookResult.getPrFilesUrl());
                } else if (isBitBucket(workspace)) {
                    prFiles = bitBucketWebhookService.fetchDiffFileChanges(
                            workspace.getVcs(), webhookResult.getPrFilesUrl());
                } else {
                    prFiles = gitHubWebhookService.fetchPrFileChanges(
                            workspace.getVcs(), workspace.getSource(), webhookResult.getPrFilesUrl());
                }
                webhookResult.setFileChanges(prFiles);
            } else {
                log.warn("Workspace {} has no VCS, cannot fetch PR file changes", workspace.getName());
                return;
            }
        }

        if (webhookResult.isPrComment()) {
            prCommentService.acknowledgeReceipt(workspace, webhookResult.getCommentId(), webhookResult.getPrNumber());
        }

        try {
            // Release events have no PR-workflow concept; everything else (push, pull_request,
            // and PR comment commands) is matched via findMatchingEvent so isPrWorkflowEnabled()/
            // isPrApplyEnabled() are available below - without those, a PR-triggered job never
            // gets prNumber set and PrCommentService.postPlanResult()/postApplyResult() silently
            // no-op (they bail out immediately when job.getPrNumber() is null/0), so "Post Plan
            // on PR" would never actually post a comment for a repo on the shared v2 webhook.
            WebhookEvent matchedEvent = webhookResult.isRelease() ? null
                    : WebhookEventMatcher.findMatchingEvent(webhookResult, workspace.getWebhook(),
                            webhookEventRepository);

            // Mirrors WebhookService.handlePrCommentCommand: a "terrakube plan"/"terrakube apply"
            // comment only starts a job when PR workflow is actually enabled on the matched event.
            if (webhookResult.isPrComment()) {
                if (!matchedEvent.isPrWorkflowEnabled()) {
                    log.info("Ignoring PR {} comment for workspace {}: PR workflow is not enabled",
                            webhookResult.getCommentCommand(), workspace.getName());
                    return;
                }
                if ("apply".equals(webhookResult.getCommentCommand())) {
                    createPrApplyJob(workspace, webhookResult, matchedEvent);
                    return;
                }
            }

            String templateId = webhookResult.isRelease()
                    ? WebhookEventMatcher.findTemplateIdRelease(webhookResult, workspace.getWebhook(),
                            webhookEventRepository)
                    : matchedEvent.getTemplateId();

            log.info("V2 webhook event {} for workspace {}, using template {}", webhookResult.getNormalizedEvent(),
                    workspace.getName(), templateId);

            Job job = buildJob(workspace, webhookResult, templateId);
            if (matchedEvent != null && matchedEvent.isPrWorkflowEnabled() && webhookResult.getPrNumber() != null) {
                job.setPrNumber(webhookResult.getPrNumber().intValue());
                job.setPrApplyEnabled(matchedEvent.isPrApplyEnabled());
            }
            if (webhookResult.isPrComment()) {
                job.setCommandCommentId(webhookResult.getCommentId());
            }
            saveAndScheduleJob(workspace, webhookResult, job);
        } catch (JobBranchPolicyException e) {
            refuseRun(workspace, webhookResult, e.getMessage());
        } catch (IllegalArgumentException e) {
            log.info("No matching template for workspace {} on event {}: {}", workspace.getName(),
                    webhookResult.getNormalizedEvent(), e.getMessage());
        } catch (Exception e) {
            log.error("Error creating job for workspace {}", workspace.getName(), e);
        }
    }

    /**
     * Mirrors WebhookService.handlePrCommentCommand's "apply" branch: unlike a "terrakube plan"
     * comment (which reuses the PR's regular template), apply always runs the workspace's default
     * template with autoApply=true, behind the same PR-apply workspace lock so ScheduleJob lets
     * only this job through (see ScheduleJob.isOwnPrApplyLock) and unlocks it on completion.
     */
    private void createPrApplyJob(Workspace workspace, WebhookResult webhookResult, WebhookEvent matchedEvent)
            throws ParseException, SchedulerException {
        Number prNumber = webhookResult.getPrNumber();
        if (!matchedEvent.isPrApplyEnabled()) {
            log.info("Rejecting PR apply comment for workspace {}: apply via PR comment is not enabled", workspace.getName());
            prCommentService.postApplyDisabledNotice(workspace, prNumber != null ? prNumber.intValue() : null);
            return;
        }

        // The job auto-approves, so its approval step does not stop anyone: check the author first.
        Optional<String> refusal = prApplyAuthorizationService.refusalReason(workspace, webhookResult,
                WebhookEventMatcher.strictestPrApplyRequirement(workspace.getWebhook(), webhookEventRepository));
        if (refusal.isPresent()) {
            prCommentService.postApplyNotAuthorizedNotice(workspace, prNumber != null ? prNumber.intValue() : null,
                    refusal.get());
            prCommentService.acknowledgeRefusal(workspace, webhookResult.getCommentId(), prNumber);
            return;
        }

        String templateId = workspace.getDefaultTemplate();
        if (templateId == null || templateId.isEmpty()) {
            log.error("No default template configured for apply in PR workflow on workspace {}", workspace.getName());
            return;
        }

        log.info("PR comment apply for workspace {}, using default template {}", workspace.getName(), templateId);
        // Before the lock below, so a refused command does not leave the workspace locked.
        enforceBranchPolicy(workspace, webhookResult, templateId);
        Job job = buildJob(workspace, webhookResult, templateId);
        job.setPrNumber(prNumber != null ? prNumber.intValue() : null);
        job.setAutoApply(true);
        job.setCommandCommentId(webhookResult.getCommentId());
        Job savedJob = AuditActorContext.withActor(webhookResult.getCreatedBy(),
                () -> jobCreationWriter.createPrApply(job,
                        WebhookService.buildPrApplyLockDescription(job.getPrNumber())));
        sendCommitStatusAndScheduleJob(workspace, webhookResult, savedJob);
    }

    /** A workspace that restricts apply to its configured branch does not run a mutating template from this event. */
    private void enforceBranchPolicy(Workspace workspace, WebhookResult webhookResult, String templateId) {
        workspaceBranchPolicy
                .vcsViolation(workspace, webhookResult.getBranchPolicySource(), webhookResult.getBranch(), templateId)
                .ifPresent(reason -> {
                    throw new JobBranchPolicyException(reason);
                });
    }

    private void refuseRun(Workspace workspace, WebhookResult webhookResult, String reason) {
        log.info("Webhook event {} refused for workspace {}: {}", webhookResult.getEvent(), workspace.getName(), reason);
        if (webhookResult.isPrComment() && webhookResult.getPrNumber() != null) {
            prCommentService.postBranchPolicyNotice(workspace, webhookResult.getPrNumber().intValue(), reason);
        }
    }

    private Job buildJob(Workspace workspace, WebhookResult webhookResult, String templateId) {
        enforceBranchPolicy(workspace, webhookResult, templateId);
        Job job = new Job();
        job.setTemplateReference(templateId);
        job.setRefresh(true);
        job.setPlanChanges(true);
        job.setRefreshOnly(false);
        job.setOverrideBranch(webhookResult.isRelease()
                ? "refs/tags/" + webhookResult.getBranch()
                : webhookResult.getBranch());
        job.setOrganization(workspace.getOrganization());
        job.setWorkspace(workspace);
        Date triggerDate = new Date(System.currentTimeMillis());
        job.setCreatedDate(triggerDate);
        job.setUpdatedDate(triggerDate);
        job.setVia(webhookResult.getVia() != null ? webhookResult.getVia() : JobVia.UI.getValue());
        job.setCommitId(webhookResult.getCommit());
        return job;
    }

    private void saveAndScheduleJob(Workspace workspace, WebhookResult webhookResult, Job job)
            throws ParseException, SchedulerException {
        Job savedJob = saveJob(webhookResult, job);
        sendCommitStatusAndScheduleJob(workspace, webhookResult, savedJob);
    }

    private Job saveJob(WebhookResult webhookResult, Job job) {
        // Auditing runs on this worker, which has no request authentication. Supplying the
        // verified actor here prevents @CreatedBy from replacing it with Internal.
        return AuditActorContext.withActor(webhookResult.getCreatedBy(),
                () -> jobCreationWriter.create(job));
    }

    private void sendCommitStatusAndScheduleJob(Workspace workspace, WebhookResult webhookResult, Job savedJob)
            throws ParseException, SchedulerException {
        if (!webhookResult.isRelease() && workspace.getVcs() != null) {
            if (isAzureDevOps(workspace)) {
                azDevOpsWebhookService.sendCommitStatus(savedJob, JobStatus.pending, null);
            } else if (isGitLab(workspace)) {
                gitLabWebhookService.sendCommitStatus(savedJob, JobStatus.pending, null);
            } else if (!isBitBucket(workspace)) {
                gitHubWebhookService.sendCommitStatus(savedJob, JobStatus.pending, null);
            }
        }
        scheduleJobService.createJobContext(savedJob);
    }

    private String generateWebhookSecret(Vcs vcs) {
        if (gitlabWebhookSigningToken && vcs != null && vcs.getVcsType() == VcsType.GITLAB) {
            byte[] keyBytes = new byte[STANDARD_WEBHOOK_SECRET_BYTES];
            SECURE_RANDOM.nextBytes(keyBytes);
            return STANDARD_WEBHOOK_SECRET_PREFIX + Base64.getEncoder().encodeToString(keyBytes);
        }
        return UUID.randomUUID().toString();
    }

    private boolean verifyGitlabToken(Map<String, String> headers, String secret) {
        if (secret == null) {
            log.error("Webhook secret is missing!");
            return false;
        }
        String tokenHeader = headers.get("x-gitlab-token");
        if (tokenHeader == null) {
            log.error("x-gitlab-token header is missing!");
            return false;
        }
        return MessageDigest.isEqual(
                tokenHeader.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
    }

    private boolean verifyStandardWebhookSignature(Map<String, String> headers, String secret, String payload) {
        return verifyStandardWebhookSignature(headers, secret, payload, Instant.now().getEpochSecond());
    }

    boolean verifyStandardWebhookSignature(
            Map<String, String> headers, String secret, String payload, long nowEpochSeconds) {
        if (payload == null || secret == null || secret.isBlank()) {
            log.error("Standard webhook payload or secret is missing!");
            return false;
        }
        String webhookId = headers.get("webhook-id");
        String webhookTimestamp = headers.get("webhook-timestamp");
        String signatureHeader = headers.get("webhook-signature");
        if (webhookId == null || webhookId.isBlank()
                || webhookTimestamp == null || webhookTimestamp.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()) {
            log.error("Required Standard Webhooks headers are missing!");
            return false;
        }

        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(webhookTimestamp.trim());
        } catch (NumberFormatException e) {
            log.error("Invalid webhook-timestamp header");
            return false;
        }
        long toleranceSeconds = webhookProperties != null ? webhookProperties.getTimestampToleranceSeconds() : 300L;
        if (timestampSeconds < 0 || toleranceSeconds < 0) {
            log.error("Invalid webhook timestamp or tolerance");
            return false;
        }
        long ageSeconds = nowEpochSeconds >= timestampSeconds
                ? nowEpochSeconds - timestampSeconds
                : timestampSeconds - nowEpochSeconds;
        if (ageSeconds > toleranceSeconds) {
            log.error("Webhook timestamp {} is outside the {}s tolerance window", timestampSeconds, toleranceSeconds);
            return false;
        }

        String encodedSecret = secret.startsWith(STANDARD_WEBHOOK_SECRET_PREFIX)
                ? secret.substring(STANDARD_WEBHOOK_SECRET_PREFIX.length())
                : secret;
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encodedSecret);
        } catch (IllegalArgumentException e) {
            log.error("Invalid Base64 webhook signing secret");
            return false;
        }
        if (keyBytes.length == 0) {
            log.error("Webhook signing secret decoded to empty key");
            return false;
        }

        try {
            String signedContent = webhookId + "." + webhookTimestamp + "." + payload;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            byte[] digest = mac.doFinal(signedContent.getBytes(StandardCharsets.UTF_8));
            String expectedSignature = STANDARD_WEBHOOK_SIGNATURE_VERSION + Base64.getEncoder().encodeToString(digest);
            byte[] expectedBytes = expectedSignature.getBytes(StandardCharsets.UTF_8);

            boolean matched = false;
            for (String candidate : signatureHeader.trim().split("\\s+")) {
                if (MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8), expectedBytes)) {
                    matched = true;
                }
            }
            if (!matched) {
                log.error("Standard webhook signature verification failed!");
                return false;
            }
            return true;
        } catch (NoSuchAlgorithmException e) {
            log.error("Error processing the webhook", e);
            return false;
        } catch (InvalidKeyException e) {
            log.error("Error parsing the secret", e);
            return false;
        }
    }

    private boolean verifyHmacSignature(Map<String, String> headers, String headerName, String secret, String payload) {
        try {
            String signatureHeader = headers.get(headerName);
            if (signatureHeader == null) {
                log.error("{} header is missing!", headerName);
                return false;
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKeySpec);
            byte[] computedHash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder(2 * computedHash.length);
            for (byte b : computedHash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) {
                    hexString.append('0');
                }
                hexString.append(hex);
            }
            String expectedSignature = "sha256=" + hexString.toString();
            if (!MessageDigest.isEqual(
                    signatureHeader.getBytes(StandardCharsets.UTF_8),
                    expectedSignature.getBytes(StandardCharsets.UTF_8))) {
                log.error("Request signature didn't match!");
                return false;
            }
            return true;
        } catch (NoSuchAlgorithmException e) {
            log.error("Error processing the webhook", e);
            return false;
        } catch (InvalidKeyException e) {
            log.error("Error parsing the secret", e);
            return false;
        }
    }

    private boolean verifyAzDevOpsToken(Map<String, String> headers, String secret) {
        String tokenHeader = headers.get("x-terrakube-token");
        if (tokenHeader == null) {
            log.error("x-terrakube-token header is missing!");
            return false;
        }
        return MessageDigest.isEqual(
                tokenHeader.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
    }
}
