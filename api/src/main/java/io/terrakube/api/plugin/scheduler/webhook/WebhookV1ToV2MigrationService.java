package io.terrakube.api.plugin.scheduler.webhook;

import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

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
 * Sequentially validates and migrates all remaining v1 workspace webhooks to shared v2
 * repository webhooks. Each workspace is migrated one by one so that:
 * <ul>
 *   <li>Legacy v1 remote hooks are cleaned up before scheduling shared v2 syncs.</li>
 *   <li>Failures on one workspace are isolated and do not block other workspaces.</li>
 *   <li>Once every workspace is migrated, subsequent API restarts find zero unmigrated webhooks
 *       and exit without making any VCS calls.</li>
 * </ul>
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
        if (unmigrated.isEmpty()) {
            log.info("No unmigrated v1 webhooks found; startup migration complete");
            return new MigrationSummary(0, 0, 0);
        }

        log.info("Found {} unmigrated v1 webhook(s); starting sequential migration to v2", unmigrated.size());
        int migrated = 0;
        int skipped = 0;
        int failed = 0;

        for (Webhook webhook : unmigrated) {
            Workspace workspace = webhook.getWorkspace();
            Vcs vcs = workspace != null ? workspace.getVcs() : null;
            String normalizedUrl = workspace != null ? RepoUrlNormalizer.normalize(workspace.getSource()) : null;

            if (workspace == null || vcs == null || normalizedUrl == null) {
                log.warn("Skipping v1 webhook {} migration: missing workspace, VCS connection, or source URL",
                        webhook.getId());
                skipped++;
                continue;
            }

            if (webhook.getRemoteHookId() != null && !webhook.getRemoteHookId().isBlank()) {
                try {
                    deleteLegacyV1Hook(workspace, vcs.getVcsType(), webhook.getRemoteHookId());
                } catch (HttpClientErrorException.NotFound _) {
                    log.info("Legacy v1 remote hook {} for workspace {} no longer exists on VCS; continuing migration",
                            webhook.getRemoteHookId(), workspace.getId());
                } catch (Exception e) {
                    log.error("Failed to delete legacy v1 webhook {} for workspace {}: {}",
                            webhook.getId(), workspace.getId(), e.getMessage(), e);
                    transactions.recordMigrationError(webhook.getId(), RepoWebhookSyncStatus.describe(e));
                    failed++;
                    continue;
                }
            }

            try {
                boolean marked = transactions.markMigrated(webhook.getId());
                if (marked) {
                    String workspaceId = workspace.getId() != null ? workspace.getId().toString() : null;
                    repoWebhookSyncScheduler.scheduleSync(normalizedUrl, workspaceId);
                    migrated++;
                    log.info("Migrated webhook {} for workspace {} ({}) to v2 and scheduled shared webhook sync",
                            webhook.getId(), workspace.getId(), normalizedUrl);
                } else {
                    skipped++;
                }
            } catch (Exception e) {
                log.error("Failed to finalize v1->v2 migration for webhook {} on workspace {}: {}",
                        webhook.getId(), workspace.getId(), e.getMessage(), e);
                failed++;
            }
        }

        MigrationSummary summary = new MigrationSummary(migrated, skipped, failed);
        log.info("Completed webhook v1->v2 startup migration: migrated={}, skipped={}, failed={}",
                summary.migrated(), summary.skipped(), summary.failed());
        return summary;
    }

    private void deleteLegacyV1Hook(Workspace workspace, VcsType vcsType, String remoteHookId) {
        switch (vcsType) {
            case GITHUB -> gitHubWebhookService.deleteWebhook(workspace, remoteHookId);
            case GITLAB -> gitLabWebhookService.deleteWebhook(workspace, remoteHookId);
            case AZURE_DEVOPS, AZURE_SP_MI -> azDevOpsWebhookService.deleteWebhook(workspace, remoteHookId);
            case BITBUCKET -> bitBucketWebhookService.deleteWebhook(workspace, remoteHookId);
            default -> throw new IllegalArgumentException("Unsupported VCS type for webhook migration: " + vcsType);
        }
    }
}
