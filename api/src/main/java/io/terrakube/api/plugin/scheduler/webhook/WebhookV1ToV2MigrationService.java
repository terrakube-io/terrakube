package io.terrakube.api.plugin.scheduler.webhook;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Migrates remaining v1 workspace webhooks to shared v2 repository webhooks and retries any
 * previously migrated webhooks that still have a pending {@code syncError} or unconfirmed legacy
 * {@code remoteHookId}.
 *
 * <p>Unmigrated webhooks are grouped by normalized repository URL so every workspace sharing a
 * repository is marked {@code migratedV2 = true} before scheduling a single
 * {@link RepoWebhookSyncJob} per repository, preventing coalescing races and ensuring shared hooks
 * include all workspaces' event types. Legacy v1 remote hook deletion runs best-effort after v2
 * sync scheduling, and {@code remoteHookId} is cleared only when deletion is confirmed.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookV1ToV2MigrationService {

    public static final Set<VcsType> SUPPORTED_VCS_TYPES = Set.of(
            VcsType.GITHUB,
            VcsType.GITLAB,
            VcsType.AZURE_DEVOPS,
            VcsType.AZURE_SP_MI,
            VcsType.BITBUCKET);

    public record MigrationSummary(int migrated, int skipped, int failed) {
    }

    private final WebhookV1ToV2MigrationTransactions transactions;
    private final GitHubWebhookService gitHubWebhookService;
    private final GitLabWebhookService gitLabWebhookService;
    private final AzDevOpsWebhookService azDevOpsWebhookService;
    private final BitBucketWebhookService bitBucketWebhookService;
    private final RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    public MigrationSummary migrateAllUnmigrated() {
        List<Webhook> unmigrated = transactions.findUnmigratedV1Webhooks(SUPPORTED_VCS_TYPES);
        List<Webhook> needsRetry = transactions.findMigratedWebhooksNeedingRetry(SUPPORTED_VCS_TYPES);

        if (unmigrated.isEmpty() && needsRetry.isEmpty()) {
            log.info("No unmigrated v1 webhooks or pending migration retries found; startup migration complete");
            return new MigrationSummary(0, 0, 0);
        }

        int migrated = 0;
        int skipped = 0;
        int failed = 0;

        if (!unmigrated.isEmpty()) {
            log.info("Found {} unmigrated v1 webhook(s); grouping by repository for migration to v2",
                    unmigrated.size());
            Map<String, List<Webhook>> groupedByRepo = new LinkedHashMap<>();
            List<Webhook> pendingCleanup = new ArrayList<>();
            for (Webhook webhook : unmigrated) {
                Workspace workspace = webhook.getWorkspace();
                Vcs vcs = workspace != null ? workspace.getVcs() : null;
                String normalizedUrl = workspace != null ? RepoUrlNormalizer.normalize(workspace.getSource()) : null;
                if (workspace == null || vcs == null || normalizedUrl == null || normalizedUrl.isBlank()) {
                    log.warn("Skipping v1 webhook {} migration: missing workspace, VCS connection, or source URL",
                            webhook.getId());
                    skipped++;
                    continue;
                }
                groupedByRepo.computeIfAbsent(normalizedUrl, _ -> new ArrayList<>()).add(webhook);
            }

            for (Map.Entry<String, List<Webhook>> entry : groupedByRepo.entrySet()) {
                String normalizedUrl = entry.getKey();
                List<Webhook> repoWebhooks = entry.getValue();
                List<Webhook> markedInGroup = new ArrayList<>();
                String seedWorkspaceId = null;

                for (Webhook webhook : repoWebhooks) {
                    try {
                        if (transactions.markMigrated(webhook.getId())) {
                            markedInGroup.add(webhook);
                            if (seedWorkspaceId == null && webhook.getWorkspace().getId() != null) {
                                seedWorkspaceId = webhook.getWorkspace().getId().toString();
                            }
                            migrated++;
                        } else {
                            skipped++;
                        }
                    } catch (Exception e) {
                        log.error("Failed to mark webhook {} on workspace {} as migrated: {}",
                                webhook.getId(), webhook.getWorkspace().getId(), e.getMessage(), e);
                        transactions.recordMigrationError(webhook.getId(), RepoWebhookSyncStatus.describe(e));
                        failed++;
                    }
                }

                if (!markedInGroup.isEmpty()) {
                    try {
                        repoWebhookSyncScheduler.scheduleSync(normalizedUrl, seedWorkspaceId);
                        log.info("Marked {} webhook(s) migrated for {} and scheduled shared v2 sync",
                                markedInGroup.size(), normalizedUrl);
                    } catch (Exception e) {
                        log.error("Failed to schedule shared webhook sync for {}: {}", normalizedUrl, e.getMessage(), e);
                        String error = RepoWebhookSyncStatus.describe(e);
                        for (Webhook webhook : markedInGroup) {
                            transactions.recordMigrationError(webhook.getId(), error);
                        }
                        failed += markedInGroup.size();
                    }
                    pendingCleanup.addAll(markedInGroup);
                }
            }

            // Second pass: run best-effort legacy v1 hook deletion only after every repository group
            // has had its shared v2 sync scheduled, so earlier deletes never delay later repos.
            for (Webhook webhook : pendingCleanup) {
                cleanupLegacyHookIfConfirmed(webhook);
            }
        }

        if (!needsRetry.isEmpty()) {
            log.info("Found {} migrated webhook(s) needing retry for syncError or legacy v1 hook cleanup",
                    needsRetry.size());
            Map<String, String> reposToResync = new LinkedHashMap<>();
            List<Webhook> retryCleanup = new ArrayList<>();
            for (Webhook webhook : needsRetry) {
                Workspace workspace = webhook.getWorkspace();
                Vcs vcs = workspace != null ? workspace.getVcs() : null;
                String normalizedUrl = workspace != null ? RepoUrlNormalizer.normalize(workspace.getSource()) : null;
                if (workspace == null || vcs == null || normalizedUrl == null || normalizedUrl.isBlank()) {
                    continue;
                }
                if (webhook.getSyncError() != null && !webhook.getSyncError().isBlank()) {
                    reposToResync.putIfAbsent(normalizedUrl,
                            workspace.getId() != null ? workspace.getId().toString() : null);
                }
                retryCleanup.add(webhook);
            }
            for (Map.Entry<String, String> entry : reposToResync.entrySet()) {
                try {
                    repoWebhookSyncScheduler.scheduleSync(entry.getKey(), entry.getValue());
                    log.info("Re-scheduled shared v2 sync for {} after previous syncError", entry.getKey());
                } catch (Exception e) {
                    log.error("Failed to re-schedule shared webhook sync for {}: {}",
                            entry.getKey(), e.getMessage(), e);
                    failed++;
                }
            }
            for (Webhook webhook : retryCleanup) {
                cleanupLegacyHookIfConfirmed(webhook);
            }
        }

        MigrationSummary summary = new MigrationSummary(migrated, skipped, failed);
        if (failed > 0) {
            log.warn("Completed webhook v1->v2 startup migration with errors: migrated={}, skipped={}, failed={}",
                    summary.migrated(), summary.skipped(), summary.failed());
        } else {
            log.info("Completed webhook v1->v2 startup migration: migrated={}, skipped={}, failed={}",
                    summary.migrated(), summary.skipped(), summary.failed());
        }
        return summary;
    }

    private void cleanupLegacyHookIfConfirmed(Webhook webhook) {
        String remoteHookId = webhook.getRemoteHookId();
        if (remoteHookId == null || remoteHookId.isBlank()) {
            return;
        }
        Workspace workspace = webhook.getWorkspace();
        VcsType vcsType = workspace != null && workspace.getVcs() != null
                ? workspace.getVcs().getVcsType()
                : null;
        if (workspace == null || vcsType == null) {
            return;
        }
        try {
            if (deleteLegacyV1Hook(workspace, vcsType, remoteHookId)) {
                transactions.clearRemoteHookId(webhook.getId());
            } else {
                log.warn("Legacy v1 hook {} on workspace {} was not confirmed deleted; keeping remoteHookId for retry",
                        remoteHookId, workspace.getId());
            }
        } catch (Exception e) {
            log.warn("Failed to delete legacy v1 hook {} on workspace {}; keeping remoteHookId for retry: {}",
                    remoteHookId, workspace.getId(), e.getMessage());
        }
    }

    private boolean deleteLegacyV1Hook(Workspace workspace, VcsType vcsType, String remoteHookId) {
        return switch (vcsType) {
            case GITHUB -> gitHubWebhookService.deleteWebhook(workspace, remoteHookId);
            case GITLAB -> gitLabWebhookService.deleteWebhook(workspace, remoteHookId);
            case AZURE_DEVOPS, AZURE_SP_MI -> azDevOpsWebhookService.deleteWebhook(workspace, remoteHookId);
            case BITBUCKET -> bitBucketWebhookService.deleteWebhook(workspace, remoteHookId);
            default -> throw new IllegalArgumentException("Unsupported VCS type for webhook migration: " + vcsType);
        };
    }
}
