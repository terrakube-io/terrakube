package io.terrakube.api.rs.hooks.webhook;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.webhook.Webhook;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class WebhookCreateGuard implements LifeCycleHook<Webhook> {
    private final EntityManager entityManager;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Webhook webhook,
                        RequestScope scope, Optional<ChangeSpec> changes) {
        UUID workspaceId = webhook.getWorkspace().getId();
        if (phase == TransactionPhase.PREFLUSH) {
            // Serialize creates before the FK insert. The non-unique index preserves legacy rows.
            entityManager.createQuery("select w.id from workspace w where w.id = :id", UUID.class)
                    .setParameter("id", workspaceId)
                    .setFlushMode(FlushModeType.COMMIT)
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                    .setHint("jakarta.persistence.lock.timeout", 5000)
                    .getResultList();
            return;
        }
        // After flush this also sees other creates in the same atomic request.
        if (!entityManager.createQuery("select h.id from webhook h where h.workspace.id = :workspace and h.id <> :id",
                        UUID.class)
                .setParameter("workspace", workspaceId)
                .setParameter("id", webhook.getId())
                .setMaxResults(1).getResultList().isEmpty()) {
            throw new WebhookManagementException(HttpStatus.CONFLICT.value(),
                    "This workspace already has a webhook. Add events to the existing webhook.");
        }
    }
}
