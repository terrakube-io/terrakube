package io.terrakube.api.rs.hooks.notification;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.notification.NotificationEventType;
import io.terrakube.api.rs.notification.NotificationTrigger;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Validates {@link NotificationTrigger} invariants before commit:
 * {@code JOB_STATUS} triggers must specify {@code jobStatus}, while {@code DRIFT_DETECTED}
 * triggers must leave {@code jobStatus} null.
 */
@Component
public class NotificationTriggerValidationHook implements LifeCycleHook<NotificationTrigger> {

    @Override
    public void execute(
            LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase,
            NotificationTrigger trigger,
            RequestScope requestScope,
            Optional<ChangeSpec> changeSpec) {
        if (trigger == null || transactionPhase != LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.CREATE
                && operation != LifeCycleHookBinding.Operation.UPDATE) {
            return;
        }
        NotificationEventType eventType = trigger.getEventType();
        if (eventType == null) {
            throw new BadRequestException("eventType must not be null");
        }
        if (eventType == NotificationEventType.JOB_STATUS && trigger.getJobStatus() == null) {
            throw new BadRequestException("jobStatus is required when eventType is JOB_STATUS");
        }
        if (eventType == NotificationEventType.DRIFT_DETECTED && trigger.getJobStatus() != null) {
            throw new BadRequestException("jobStatus must be null when eventType is DRIFT_DETECTED");
        }
    }
}
