package io.terrakube.api.plugin.scheduler.webhook;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Isolated transaction boundaries for {@link WebhookV1ToV2MigrationService} so outbound VCS API
 * calls run outside of database transactions while each webhook's state transition commits
 * independently before scheduling {@link RepoWebhookSyncJob}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookV1ToV2MigrationTransactions {

    private final WebhookRepository webhookRepository;

    @Transactional(readOnly = true)
    public List<Webhook> findUnmigratedV1Webhooks(Set<VcsType> types) {
        return webhookRepository.findUnmigratedV1Webhooks(types);
    }

    /**
     * Marks a single webhook as migrated to v2 in its own committed transaction so the
     * downstream {@link RepoWebhookSyncJob} immediately observes {@code migratedV2 = true}.
     *
     * @return {@code true} if the webhook was transitioned from v1 to v2, {@code false} if it
     *         was already migrated or no longer exists.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markMigrated(UUID webhookId) {
        Webhook webhook = webhookRepository.findById(webhookId).orElse(null);
        if (webhook == null || webhook.isMigratedV2()) {
            return false;
        }
        webhook.setMigratedV2(true);
        webhook.setRemoteHookId(null);
        webhook.setSyncError(null);
        webhookRepository.save(webhook);
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordMigrationError(UUID webhookId, String error) {
        Webhook webhook = webhookRepository.findById(webhookId).orElse(null);
        if (webhook == null) {
            return;
        }
        String message = error == null || error.length() <= RepoWebhookSyncStatus.MAX_LENGTH
                ? error
                : error.substring(0, RepoWebhookSyncStatus.MAX_LENGTH);
        webhook.setSyncError(message);
        webhookRepository.save(webhook);
    }
}
