package io.terrakube.api.plugin.vcs;

import java.nio.charset.StandardCharsets;
import java.util.*;

import io.terrakube.api.plugin.execution.JobBranchPolicyException;
import io.terrakube.api.plugin.execution.WorkspaceBranchPolicy;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.plugin.security.audit.AuditActorContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.WebhookEventRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEventType;
import io.terrakube.api.rs.workspace.Workspace;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@AllArgsConstructor
@Slf4j
@Service
public class WebhookService {

    private final WebhookPathMatcher webhookPathMatcher = new WebhookPathMatcher();

    WebhookRepository webhookRepository;
    WebhookEventRepository webhookEventRepository;
    GitHubWebhookService gitHubWebhookService;
    GitLabWebhookService gitLabWebhookService;
    BitBucketWebhookService bitBucketWebhookService;
    AzDevOpsWebhookService azDevOpsWebhookService;
    JobRepository jobRepository;
    JobCreationWriter jobCreationWriter;
    ScheduleJobService scheduleJobService;
    ObjectMapper objectMapper;
    WorkspaceRepository workspaceRepository;
    PrCommentService prCommentService;
    WorkspaceBranchPolicy workspaceBranchPolicy;
    WebhookProperties webhookProperties;
    ModuleRefreshTransactions moduleRefreshTransactions;
    PrApplyAuthorizationService prApplyAuthorizationService;

    @Transactional
    public String processWebhook(String webhookId, String jsonPayload, Map<String, String> headers) {
        // HTTP header names are case-insensitive; provider services look them up in lowercase.
        headers = WebhookHeaders.caseInsensitive(headers);
        String result = "";
        Optional<Webhook> webhookOptional = webhookRepository.findById(UUID.fromString(webhookId));
        if (webhookOptional.isEmpty()) {
            log.warn("Webhook {} not found", webhookId);
            return result;
        }
        Webhook webhook = webhookOptional.get();
        Workspace workspace = webhook.getWorkspace();
        Vcs vcs = workspace.getVcs();

        // if the VCS is empty we cannot process the webhook
        if (vcs == null) {
            log.error("VCS not found for workspace {} with id {}", workspace.getName(), workspace.getId());
            return result;
        }

        if (webhook.isMigratedV2() && isSharedWebhookProvider(vcs.getVcsType())) {
            log.warn("Ignoring v1 webhook delivery for webhook {} because it has been migrated to v2", webhookId);
            return result;
        }

        WebhookResult webhookResult = new WebhookResult();
        String base64WorkspaceId = Base64.getEncoder()
                .encodeToString(workspace.getId().toString().getBytes(StandardCharsets.UTF_8));
        switch (vcs.getVcsType()) {
            case GITHUB:
                webhookResult = gitHubWebhookService.processWebhook(jsonPayload, headers,
                        base64WorkspaceId, vcs, workspace.getSource());
                break;
            case GITLAB:
                webhookResult = gitLabWebhookService.processWebhook(jsonPayload, headers,
                        base64WorkspaceId, workspace);
                break;
            case BITBUCKET:
                webhookResult = bitBucketWebhookService.processWebhook(jsonPayload, headers,
                        base64WorkspaceId);
                break;
            case AZURE_DEVOPS:
            case AZURE_SP_MI:
                webhookResult = azDevOpsWebhookService.processWebhook(jsonPayload, headers,
                        base64WorkspaceId, workspace);
                break;
            default:
                break;
        }

        log.info("webhook result {}", webhookResult);

        if (!webhookResult.isValid()
                || webhookResult.getEvent().equals(String.valueOf(WebhookEventType.PING).toLowerCase()))
            return result;

        if (webhookResult.getTag() != null) {
            moduleRefreshTransactions.markDueBySource(RepoUrlNormalizer.normalize(workspace.getSource()),
                    webhookResult.getTag());
        }
        if (webhookResult.isModuleOnly()) {
            return result;
        }

        if (!WebhookEventMatcher.shouldProcessPullRequest(workspace, webhookResult,
                webhookProperties.isPrBaseBranchFilter())) {
            return result;
        }

        try {
            if (webhookResult.isPrComment()) {
                handlePrCommentCommand(webhookResult, webhook, workspace);
            } else if (webhookResult.isRelease()) {
                String templateId = findTemplateIdRelease(webhookResult, webhook);
                log.info("webhook event {} for workspace {}, using template with id {}", webhookResult.getNormalizedEvent(),
                        workspace.getName(), templateId);
                createAndScheduleJob(templateId, webhookResult, workspace);
            } else {
                WebhookEvent matchedEvent = findMatchingEvent(webhookResult, webhook);
                log.info("webhook event {} for workspace {}, using template with id {}", webhookResult.getNormalizedEvent(),
                        workspace.getName(), matchedEvent.getTemplateId());
                Job savedJob = createAndScheduleJob(matchedEvent.getTemplateId(), webhookResult, workspace);

                if (matchedEvent.isPrWorkflowEnabled() && webhookResult.getPrNumber() != null) {
                    savedJob.setPrNumber(webhookResult.getPrNumber().intValue());
                    savedJob.setPrApplyEnabled(matchedEvent.isPrApplyEnabled());
                    jobRepository.save(savedJob);
                }

                sendCommitStatus(savedJob);
            }
        } catch (JobBranchPolicyException e) {
            refuseRun(workspace, webhookResult, e.getMessage());
        } catch (IllegalArgumentException e) {
            // A provider sends every event its hook is subscribed to, so an event with no
            // template configured in Terrakube is an ordinary outcome rather than a
            // failure. Logging it as an error made a working setup look broken. The
            // polled-push path above already treats this case the same way.
            log.info("No template configured for webhook event on workspace {}: {}", workspace.getName(),
                    e.getMessage());
        } catch (Exception e) {
            log.error("Error creating the job", e);
        }
        return result;
    }

    void handlePrCommentCommand(WebhookResult webhookResult, Webhook webhook, Workspace workspace) throws Exception {
        String command = webhookResult.getCommentCommand();
        log.info("PR comment command '{}' received for workspace {}", command, workspace.getName());

        acknowledgeCommand(workspace, webhookResult);

        WebhookEvent matchedEvent = findMatchingEvent(webhookResult, webhook);

        if ("plan".equals(command)) {
            if (!matchedEvent.isPrWorkflowEnabled()) {
                log.info("Ignoring PR plan comment for workspace {}: PR workflow is not enabled", workspace.getName());
                return;
            }
            log.info("PR comment plan for workspace {}, using template {}", workspace.getName(), matchedEvent.getTemplateId());
            Job savedJob = createAndScheduleJob(matchedEvent.getTemplateId(), webhookResult, workspace);
            savedJob.setPrNumber(webhookResult.getPrNumber() != null ? webhookResult.getPrNumber().intValue() : null);
            savedJob.setPrApplyEnabled(matchedEvent.isPrApplyEnabled());
            savedJob.setCommandCommentId(webhookResult.getCommentId());
            jobRepository.save(savedJob);
            sendCommitStatus(savedJob);
        } else if ("apply".equals(command)) {
            Integer prNumber = webhookResult.getPrNumber() != null ? webhookResult.getPrNumber().intValue() : null;
            if (!matchedEvent.isPrWorkflowEnabled() || !matchedEvent.isPrApplyEnabled()) {
                log.info("Rejecting PR apply comment for workspace {}: apply via PR comment is not enabled", workspace.getName());
                prCommentService.postApplyDisabledNotice(workspace, prNumber);
                return;
            }
            // The job auto-approves, so its approval step does not stop anyone: check the author first.
            Optional<String> refusal = prApplyAuthorizationService.refusalReason(workspace, webhookResult,
                    WebhookEventMatcher.strictestPrApplyRequirement(webhook, webhookEventRepository));
            if (refusal.isPresent()) {
                prCommentService.postApplyNotAuthorizedNotice(workspace, prNumber, refusal.get());
                prCommentService.acknowledgeRefusal(workspace, webhookResult.getCommentId(), webhookResult.getPrNumber());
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
            Job job = buildJob(templateId, webhookResult, workspace);
            job.setPrNumber(prNumber);
            job.setAutoApply(true);
            job.setCommandCommentId(webhookResult.getCommentId());
            Job savedJob = AuditActorContext.withActor(webhookResult.getCreatedBy(),
                    () -> jobCreationWriter.createPrApply(job, buildPrApplyLockDescription(prNumber)));
            scheduleJobService.createJobContextAfterCommit(savedJob);
            sendCommitStatus(savedJob);
        }
    }

    /**
     * Shared with ScheduleJob's workspace-lock guard, which must recognize this exact lock as
     * belonging to the auto-apply job it created, so that job (and only that job) can proceed
     * and eventually release the lock once it finishes.
     */
    public static String buildPrApplyLockDescription(Integer prNumber) {
        return "Locked by PR #" + prNumber + " apply";
    }

    private void acknowledgeCommand(Workspace workspace, WebhookResult webhookResult) {
        prCommentService.acknowledgeReceipt(workspace, webhookResult.getCommentId(), webhookResult.getPrNumber());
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

    private Job createAndScheduleJob(String templateId, WebhookResult webhookResult, Workspace workspace) throws Exception {
        Job job = buildJob(templateId, webhookResult, workspace);
        // @PrePersist auditing runs during save, inside the outer webhook transaction.
        Job savedJob = AuditActorContext.withActor(webhookResult.getCreatedBy(),
                () -> jobCreationWriter.create(job));
        scheduleJobService.createJobContextAfterCommit(savedJob);
        return savedJob;
    }

    private Job buildJob(String templateId, WebhookResult webhookResult, Workspace workspace) {
        enforceBranchPolicy(workspace, webhookResult, templateId);
        Job job = new Job();
        job.setTemplateReference(templateId);
        job.setRefresh(true);
        job.setPlanChanges(true);
        job.setRefreshOnly(false);
        job.setOverrideBranch(webhookResult.isRelease() ? "refs/tags/" + webhookResult.getBranch() : webhookResult.getBranch());
        job.setOrganization(workspace.getOrganization());
        job.setWorkspace(workspace);
        Date triggerDate = new Date(System.currentTimeMillis());
        job.setCreatedDate(triggerDate);
        job.setUpdatedDate(triggerDate);
        job.setVia(webhookResult.getVia() != null ? webhookResult.getVia() : JobVia.UI.getValue());
        job.setCommitId(webhookResult.getCommit());
        job.setComments(webhookResult.getRunTitle());
        return job;
    }

    /**
     * Triggers a plan for a push detected by outbound polling, reusing the same event matching and
     * job scheduling as an inbound webhook. Returns true when a job was created.
     */
    @Transactional
    public boolean triggerPolledPush(UUID webhookId, WebhookResult webhookResult) {
        Webhook webhook = webhookRepository.findById(webhookId).orElse(null);
        if (webhook == null) {
            log.warn("Polled webhook {} no longer exists", webhookId);
            return false;
        }
        Workspace workspace = webhook.getWorkspace();
        try {
            WebhookEvent matchedEvent = findMatchingPushEventForPoll(webhookResult, webhook);
            log.info("Polled push for workspace {}, using template with id {}", workspace.getName(),
                    matchedEvent.getTemplateId());
            Job savedJob = createAndScheduleJob(matchedEvent.getTemplateId(), webhookResult, workspace);
            sendCommitStatus(savedJob);
            return true;
        } catch (JobBranchPolicyException e) {
            refuseRun(workspace, webhookResult, e.getMessage());
            return false;
        } catch (IllegalArgumentException e) {
            log.info("No matching push event for polled commit on workspace {}: {}", workspace.getName(),
                    e.getMessage());
            return false;
        } catch (Exception e) {
            log.error("Error creating job for polled push on workspace {}", workspace.getName(), e);
            return false;
        }
    }

    /**
     * Event matching for polled pushes: the branch must match, and the path filter is applied only
     * when the changed files are known. When the file list is empty/unknown (the diff couldn't be
     * resolved) a detected commit still triggers, so polling reliably runs on any new commit rather
     * than silently dropping it.
     */
    private WebhookEvent findMatchingPushEventForPoll(WebhookResult result, Webhook webhook) {
        return webhookEventRepository
                .findByWebhookAndEventOrderByPriorityAsc(webhook, WebhookEventType.PUSH)
                .stream()
                .filter(webhookEvent -> checkBranch(result.getBranch(), webhookEvent)
                        && (result.getFileChanges() == null || result.getFileChanges().isEmpty()
                                || checkFileChanges(result.getFileChanges(), webhookEvent)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No PUSH webhook event matches branch " + result.getBranch()));
    }

    private WebhookEvent findMatchingEvent(WebhookResult result, Webhook webhook) {
        return WebhookEventMatcher.findMatchingEvent(result, webhook, webhookEventRepository);
    }

    @Transactional
    public void createOrUpdateWorkspaceWebhook(Webhook webhook) {
        Webhook persistedWebhook = webhookRepository.findById(webhook.getId())
                .orElseThrow(() -> new IllegalArgumentException("Webhook not found"));

        Workspace workspace = persistedWebhook.getWorkspace();
        if (workspace == null) {
            log.warn("There is no workspace defined for webhook {}", webhook.getId());
            throw new IllegalArgumentException("No workspace defined for webhook");
        }

        if (workspace.getVcs() == null) {
            log.warn("There is no VCS defined for workspace {}, skipping webhook creation", workspace.getName());
            throw new IllegalArgumentException("No VCS defined for workspace");
        }

        String webhookRemoteId = "";

        Vcs vcs = workspace.getVcs();
        switch (vcs.getVcsType()) {
            case GITHUB:
                webhookRemoteId = gitHubWebhookService.createOrUpdateWebhook(workspace, persistedWebhook);
                break;
            case GITLAB:
                webhookRemoteId = gitLabWebhookService.createOrUpdateWebhook(workspace, persistedWebhook);
                break;
            case BITBUCKET:
                webhookRemoteId = bitBucketWebhookService.createOrUpdateWebhook(workspace, persistedWebhook);
                break;
            case AZURE_DEVOPS:
            case AZURE_SP_MI:
                webhookRemoteId = azDevOpsWebhookService.createOrUpdateWebhook(workspace, persistedWebhook);
                break;
            default:
                break;
        }

        if (webhookRemoteId.isEmpty()) {
            log.error("Error creating the webhook");
            throw new IllegalArgumentException("Error creating/updating the webhook");
        }

        persistedWebhook.setRemoteHookId(webhookRemoteId);
    }

    @Transactional
    public void deleteWorkspaceWebhook(Webhook webhook) {
        Workspace workspace = webhook.getWorkspace();
        if (workspace.getVcs() == null) {
            log.warn("There is no VCS defined for workspace {}, skipping webhook creation", workspace.getName());
            return;
        }
        if (webhook.getRemoteHookId() == null || webhook.getRemoteHookId().isEmpty()) {
            log.warn("No remote hook id found for webhook {} on workspace {}, skipping webhook deletion",
                    webhook.getId(), workspace.getName());
            return;
        }

        Vcs vcs = workspace.getVcs();
        switch (vcs.getVcsType()) {
            case GITHUB:
                gitHubWebhookService.deleteWebhook(workspace, webhook.getRemoteHookId());
                break;
            case GITLAB:
                gitLabWebhookService.deleteWebhook(workspace, webhook.getRemoteHookId());
                break;
            case BITBUCKET:
                bitBucketWebhookService.deleteWebhook(workspace, webhook.getRemoteHookId());
                break;
            case AZURE_DEVOPS:
            case AZURE_SP_MI:
                azDevOpsWebhookService.deleteWebhook(workspace, webhook.getRemoteHookId());
                break;
            default:
                break;
        }
    }

    private boolean checkBranch(String webhookBranch, WebhookEvent webhookEvent) {
        String[] branchList = webhookEvent.getBranch().split(",");
        for (String branch : branchList) {
            branch = branch.trim();
            if (webhookBranch.matches(branch)) {
                return true;
            }
        }
        return false;
    }

    private boolean checkFileChanges(List<String> files, WebhookEvent webhookEvent) {
        if (webhookPathMatcher.matchesAny(files, webhookEvent)) {
            log.info(
                    "Changed files {} match configured {} webhook paths {}",
                    files,
                    webhookPathMatcher.resolvePathType(webhookEvent),
                    webhookEvent.getPath()
            );
            return true;
        }

        log.info(
                "Changed files {} don't match configured {} webhook paths {}",
                files,
                webhookPathMatcher.resolvePathType(webhookEvent),
                webhookEvent.getPath()
        );
        return false;
    }

    private String findTemplateId(WebhookResult result, Webhook webhook) {
        return WebhookEventMatcher.findTemplateId(result, webhook, webhookEventRepository);
    }

    private String findTemplateIdRelease(WebhookResult result, Webhook webhook) {
        return WebhookEventMatcher.findTemplateIdRelease(result, webhook, webhookEventRepository);
    }

    private static boolean isSharedWebhookProvider(io.terrakube.api.rs.vcs.VcsType vcsType) {
        return vcsType == io.terrakube.api.rs.vcs.VcsType.GITHUB
                || vcsType == io.terrakube.api.rs.vcs.VcsType.GITLAB
                || vcsType == io.terrakube.api.rs.vcs.VcsType.AZURE_SP_MI
                || vcsType == io.terrakube.api.rs.vcs.VcsType.AZURE_DEVOPS
                || vcsType == io.terrakube.api.rs.vcs.VcsType.BITBUCKET;
    }

    private void sendCommitStatus(Job job) {
        switch (job.getWorkspace().getVcs().getVcsType()) {
            case GITHUB:
                gitHubWebhookService.sendCommitStatus(job, JobStatus.pending, null);
                break;
            case GITLAB:
                gitLabWebhookService.sendCommitStatus(job, JobStatus.pending, null);
                break;
            case AZURE_DEVOPS:
            case AZURE_SP_MI:
                azDevOpsWebhookService.sendCommitStatus(job, JobStatus.pending, null);
                break;
            default:
                break;
        }
    }
}
