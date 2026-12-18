package io.terrakube.api.rs.hooks.webhook;

import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.HttpClientErrorException;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class WebhookManageHook implements LifeCycleHook<Webhook> {
    @Autowired
    WebhookService webhookService;

    @Autowired
    GitHubWebhookService gitHubWebhookService;

    @Autowired
    GitLabWebhookService gitLabWebhookService;

    @Autowired
    AzDevOpsWebhookService azDevOpsWebhookService;

    @Autowired
    BitBucketWebhookService bitBucketWebhookService;

    @Autowired
    RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    @Autowired
    WebhookProperties webhookProperties;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Webhook elideEntity, RequestScope requestScope,
            Optional<ChangeSpec> changes) {
        switch (operation) {
            case CREATE:
            case UPDATE:
                switch (phase) {
                    case PRECOMMIT:
                        try {
                            if (operation == Operation.CREATE && isWebhookV1Disabled()
                                    && isSharedWebhookProvider(elideEntity) && !elideEntity.isMigratedV2()) {
                                log.info("Webhook v1 is disabled; forcing migratedV2=true for new webhook on workspace {}",
                                        elideEntity.getWorkspace().getId());
                                elideEntity.setMigratedV2(true);
                            }
                            if (isMigratedV2Shared(elideEntity)) {
                                // Best-effort cleanup of the old per-workspace hook; only clear
                                // remoteHookId when deletion is confirmed so transient errors do
                                // not block saving or orphan remote hooks.
                                if (elideEntity.getRemoteHookId() != null && !elideEntity.getRemoteHookId().isEmpty()) {
                                    if (deleteWorkspaceHook(elideEntity)) {
                                        elideEntity.setRemoteHookId(null);
                                    }
                                }
                            } else if (operation == Operation.UPDATE && isWebhookV1Disabled()
                                    && isSharedWebhookProvider(elideEntity)) {
                                throw new WebhookManagementException(HttpStatus.BAD_REQUEST.value(),
                                        "Webhook v1 is disabled; migrate this webhook to the shared v2 webhook first");
                            } else {
                                webhookService.createOrUpdateWorkspaceWebhook(elideEntity);
                            }
                        } catch (WebhookManagementException e) {
                            throw e;
                        } catch (HttpClientErrorException e) {
                            throw new WebhookManagementException(HttpStatus.FAILED_DEPENDENCY.value(),
                                    buildPermissionErrorMessage(elideEntity, e));
                        } catch (Exception e) {
                            throw new WebhookManagementException(HttpStatus.FAILED_DEPENDENCY.value(),
                                    "Failed to create/update webhook: " + e.getMessage());
                        }
                        break;

                    case POSTCOMMIT:
                        // Only now is the workspace's migrated Webhook/WebhookEvent
                        // data durably committed and visible to the job's own query.
                        //
                        // Scheduled whenever the workspace is backed by a shared
                        // webhook provider (GitHub or GitLab) at all, not just when
                        // currently migrated-v2: a revert (migratedV2 true -> false)
                        // needs this too, so the job can notice this workspace no
                        // longer shares the URL and either resync the remaining
                        // migrated workspaces' event types or, if this was the last
                        // one, clean up the now-orphaned shared webhook. The job
                        // itself is cheap and already a no-op when there's nothing to
                        // do, so this isn't gated on isMigratedV2Shared.
                        try {
                            if (isSharedWebhookProvider(elideEntity)) {
                                scheduleSync(elideEntity);
                            }
                        } catch (Exception e) {
                            log.error("Failed to schedule repo webhook sync after create/update", e);
                        }
                        break;

                    default:
                        break;
                }
                break;
            case DELETE:
                switch (phase) {
                    case POSTCOMMIT:
                        try {
                            if (isMigratedV2Shared(elideEntity)) {
                                scheduleSync(elideEntity);
                            } else {
                                webhookService.deleteWorkspaceWebhook(elideEntity);
                            }
                        } catch (Exception e) {
                            throw new WebhookManagementException(HttpStatus.FAILED_DEPENDENCY.value(),
                                    "Failed to delete webhook: " + e.getMessage());
                        }
                        break;

                    default:
                        break;
                }
                break;
            default:
                break;
        }
    }

    private boolean isWebhookV1Disabled() {
        return webhookProperties != null && webhookProperties.getV1().isDisabled();
    }

    private boolean isMigratedV2Shared(Webhook elideEntity) {
        return elideEntity.isMigratedV2() && isSharedWebhookProvider(elideEntity);
    }

    // GitHub, GitLab, Azure DevOps (AZURE_SP_MI / AZURE_DEVOPS), and Bitbucket participate in the shared,
    // repository-level (v2) webhook flow reconciled asynchronously by
    // RepoWebhookSyncJob.
    static boolean isSharedWebhookProvider(Webhook elideEntity) {
        VcsType vcsType = vcsType(elideEntity);
        return vcsType == VcsType.GITHUB
                || vcsType == VcsType.GITLAB
                || vcsType == VcsType.AZURE_SP_MI
                || vcsType == VcsType.AZURE_DEVOPS
                || vcsType == VcsType.BITBUCKET;
    }

    private static VcsType vcsType(Webhook elideEntity) {
        return elideEntity.getWorkspace() != null && elideEntity.getWorkspace().getVcs() != null
                ? elideEntity.getWorkspace().getVcs().getVcsType()
                : null;
    }

    private boolean deleteWorkspaceHook(Webhook elideEntity) {
        VcsType type = vcsType(elideEntity);
        try {
            if (type == VcsType.GITLAB) {
                return gitLabWebhookService.deleteWebhook(elideEntity.getWorkspace(), elideEntity.getRemoteHookId());
            } else if (type == VcsType.AZURE_SP_MI || type == VcsType.AZURE_DEVOPS) {
                return azDevOpsWebhookService.deleteWebhook(elideEntity.getWorkspace(), elideEntity.getRemoteHookId());
            } else if (type == VcsType.BITBUCKET) {
                return bitBucketWebhookService.deleteWebhook(elideEntity.getWorkspace(), elideEntity.getRemoteHookId());
            } else {
                return gitHubWebhookService.deleteWebhook(elideEntity.getWorkspace(), elideEntity.getRemoteHookId());
            }
        } catch (Exception e) {
            log.warn("Failed to delete legacy v1 hook {} for workspace {}; keeping remoteHookId for retry: {}",
                    elideEntity.getRemoteHookId(), elideEntity.getWorkspace().getId(), e.getMessage());
            return false;
        }
    }

    private void scheduleSync(Webhook elideEntity) {
        String normalizedUrl = RepoUrlNormalizer.normalize(elideEntity.getWorkspace().getSource());
        if (normalizedUrl == null) {
            log.warn("Skipping repo webhook sync for workspace {}: workspace has no source URL",
                    elideEntity.getWorkspace().getId());
            return;
        }
        String workspaceId = elideEntity.getWorkspace().getId() == null ? null : elideEntity.getWorkspace().getId().toString();
        repoWebhookSyncScheduler.scheduleSync(normalizedUrl, workspaceId);
    }

    private String buildPermissionErrorMessage(Webhook webhook, HttpClientErrorException e) {
        int statusCode = e.getStatusCode().value();
        if (statusCode == HttpStatus.FORBIDDEN.value() || statusCode == HttpStatus.UNAUTHORIZED.value()) {
            boolean hasPrWorkflow = webhook.getEvents() != null && webhook.getEvents().stream()
                    .anyMatch(WebhookEvent::isPrWorkflowEnabled);
            String required = hasPrWorkflow
                    ? "'Webhooks: write' permission, and 'Pull requests: write' permission because PR Workflow is enabled on this webhook"
                    : "'Webhooks: write' permission";
            return "The VCS connection does not have sufficient permissions to create/update this webhook on the linked repository. Please ensure the VCS connection has "
                    + required + ".";
        }
        return "Failed to create/update webhook: " + e.getMessage();
    }

}
