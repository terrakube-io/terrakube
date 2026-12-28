package io.terrakube.api.rs.hooks.webhook;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.workspace.Workspace;
import org.springframework.http.HttpStatus;

import java.util.Optional;

/** Keep existing webhooks and events with their original parents. */
public class WebhookOwnershipGuard implements LifeCycleHook<Object> {

    @Override
    public void execute(Operation operation, TransactionPhase phase, Object entity,
                        RequestScope requestScope, Optional<ChangeSpec> changes) {
        changes.ifPresent(change -> {
            Object original = change.getOriginal();
            Object modified = change.getModified();
            // Workspace.webhook is computed, so Elide does not update the owning side.
            if (entity instanceof Workspace destination && modified instanceof Webhook incoming) {
                checkWorkspace(incoming.getWorkspace(), destination);
            } else if (entity instanceof Webhook && original instanceof Workspace source) {
                checkWorkspace(source, (Workspace) modified);
            } else if (entity instanceof WebhookEvent && modified instanceof Webhook destination
                    && (!(original instanceof Webhook source) || !source.getId().equals(destination.getId()))) {
                // Deletion can clear the inverse link. An existing event cannot then be reattached.
                throw new WebhookManagementException(HttpStatus.BAD_REQUEST.value(),
                        "A webhook event cannot be moved to another webhook.");
            }
        });
    }

    private static void checkWorkspace(Workspace source, Workspace destination) {
        if (destination == null || !source.getId().equals(destination.getId())) {
            throw new WebhookManagementException(HttpStatus.BAD_REQUEST.value(),
                    "A webhook cannot be moved to another workspace.");
        }
    }
}
