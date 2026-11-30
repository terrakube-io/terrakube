package io.terrakube.api.rs.hooks.webhook;

import java.util.Optional;

import org.apache.hc.core5.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;

/**
 * Rejects attempts to revert an already-migrated v2 webhook back to v1 ({@code migratedV2}
 * transitioning from {@code true} to {@code false}) when {@code io.terrakube.webhook.v1.disabled}
 * is enabled, while allowing unrelated updates (such as trigger edits) on untouched v1 webhooks.
 */
public class WebhookV1RevertGuardHook implements LifeCycleHook<Webhook> {

    @Autowired
    WebhookProperties webhookProperties;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Webhook elideEntity, RequestScope requestScope,
            Optional<ChangeSpec> changes) {
        if (operation != Operation.UPDATE || phase != TransactionPhase.PRECOMMIT) {
            return;
        }
        if (webhookProperties == null || !webhookProperties.getV1().isDisabled()) {
            return;
        }
        boolean revertingToV1 = changes
                .filter(change -> "migratedV2".equals(change.getFieldName()))
                .map(change -> Boolean.TRUE.equals(change.getOriginal()) && Boolean.FALSE.equals(change.getModified()))
                .orElse(false);
        if (revertingToV1 && isSharedWebhookProvider(elideEntity)) {
            throw new WebhookManagementException(HttpStatus.SC_BAD_REQUEST,
                    "Webhook v1 is disabled; switching to webhook v1 is not allowed");
        }
    }

    private boolean isSharedWebhookProvider(Webhook webhook) {
        VcsType vcsType = webhook.getWorkspace() != null && webhook.getWorkspace().getVcs() != null
                ? webhook.getWorkspace().getVcs().getVcsType()
                : null;
        return vcsType == VcsType.GITHUB
                || vcsType == VcsType.GITLAB
                || vcsType == VcsType.AZURE_SP_MI
                || vcsType == VcsType.AZURE_DEVOPS
                || vcsType == VcsType.BITBUCKET;
    }
}
