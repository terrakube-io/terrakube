package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.apache.hc.core5.http.HttpStatus;
import org.quartz.CronExpression;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Optional;

/**
 * Validates workspace drift schedule configuration ({@code driftTimezone} and {@code driftCron}) on
 * {@code CREATE} and {@code UPDATE} before commit so invalid values return {@code 400 Bad Request}.
 */
@Component
public class WorkspaceDriftConfigValidationHook implements LifeCycleHook<Workspace> {

    @Override
    public void execute(
            LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase,
            Workspace workspace,
            RequestScope requestScope,
            Optional<ChangeSpec> changeSpec) {
        if (workspace == null || transactionPhase != LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.CREATE
                && operation != LifeCycleHookBinding.Operation.UPDATE) {
            return;
        }
        if (workspace.getDriftTimezone() != null) {
            String timezone = workspace.getDriftTimezone();
            if (timezone.isBlank()) {
                throw new WorkspaceManagementException(HttpStatus.SC_BAD_REQUEST,
                        "driftTimezone must not be blank");
            }
            try {
                ZoneId.of(timezone);
            } catch (DateTimeException e) {
                throw new WorkspaceManagementException(HttpStatus.SC_BAD_REQUEST,
                        "Invalid driftTimezone: " + timezone);
            }
        }
        if (workspace.isDriftDetectionEnabled()
                && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM) {
            String cron = workspace.getDriftCron();
            if (cron == null || cron.isBlank() || !CronExpression.isValidExpression(cron)) {
                throw new WorkspaceManagementException(HttpStatus.SC_BAD_REQUEST,
                        "A valid Quartz cron expression is required when driftScheduleMode is CUSTOM");
            }
        }
    }
}
