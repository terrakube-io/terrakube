package io.terrakube.api.rs.hooks.webhook;

import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.rs.webhook.Webhook;

/**
 * Rejects attempts to revert an already-migrated v2 webhook back to v1 ({@code migratedV2}
 * transitioning from {@code true} to {@code false}) when {@code io.terrakube.webhook.v1.disabled}
 * is enabled, while allowing unrelated updates (such as trigger edits) on untouched v1 webhooks.
 *
 * <p>Bound to {@link TransactionPhase#PRESECURITY} so Elide invokes it synchronously before
 * queuing {@link TransactionPhase#PRECOMMIT} attribute or entity hooks (preventing
 * {@link WebhookManageHook} from creating a remote v1 hook in the same request).
 */
public class WebhookV1RevertGuardHook implements LifeCycleHook<Webhook> {

    @Autowired
    WebhookProperties webhookProperties;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Webhook elideEntity, RequestScope requestScope,
            Optional<ChangeSpec> changes) {
        if (operation != Operation.UPDATE || phase != TransactionPhase.PRESECURITY) {
            return;
        }
        if (webhookProperties == null || !webhookProperties.getV1().isDisabled()) {
            return;
        }
        boolean revertingToV1 = changes
                .filter(change -> "migratedV2".equals(change.getFieldName()))
                .map(change -> Boolean.TRUE.equals(change.getOriginal()) && Boolean.FALSE.equals(change.getModified()))
                .orElse(false);
        if (revertingToV1 && WebhookManageHook.isSharedWebhookProvider(elideEntity)) {
            throw new WebhookManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Webhook v1 is disabled; switching to webhook v1 is not allowed");
        }
    }
}
