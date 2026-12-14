package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.springframework.http.HttpStatus;
import org.quartz.CronExpression;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Date;
import java.util.Optional;

/**
 * Validates workspace drift schedule configuration ({@code driftTimezone} and {@code driftCron}) on
 * {@code CREATE} and {@code UPDATE} before commit so invalid values return {@code 400 Bad Request}.
 */
@Component
public class WorkspaceDriftConfigValidationHook implements LifeCycleHook<Workspace> {

    public static final int DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES = 15;

    private final int minCustomIntervalMinutes;

    public WorkspaceDriftConfigValidationHook() {
        this(DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES);
    }

    @Autowired
    public WorkspaceDriftConfigValidationHook(
            @Value("${io.terrakube.workspace.drift.minCustomIntervalMinutes:"
                    + DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES + "}") int minCustomIntervalMinutes) {
        this.minCustomIntervalMinutes = minCustomIntervalMinutes;
    }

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
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "driftTimezone must not be blank");
            }
            try {
                ZoneId.of(timezone);
            } catch (DateTimeException e) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Invalid driftTimezone: " + timezone);
            }
        }
        if (workspace.isDriftDetectionEnabled()
                && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM) {
            String cron = workspace.getDriftCron();
            if (cron == null || cron.isBlank() || !CronExpression.isValidExpression(cron)) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "A valid Quartz cron expression is required when driftScheduleMode is CUSTOM");
            }
            validateMinimumInterval(cron);
        }
    }

    private void validateMinimumInterval(String cron) {
        if (minCustomIntervalMinutes <= 0) {
            return;
        }
        try {
            CronExpression expression = new CronExpression(cron);
            Date first = expression.getNextValidTimeAfter(new Date());
            Date second = first != null ? expression.getNextValidTimeAfter(first) : null;
            Date third = second != null ? expression.getNextValidTimeAfter(second) : null;
            long gap1 = (first != null && second != null) ? (second.getTime() - first.getTime()) : Long.MAX_VALUE;
            long gap2 = (second != null && third != null) ? (third.getTime() - second.getTime()) : Long.MAX_VALUE;
            long minMillis = (long) minCustomIntervalMinutes * 60_000L;
            if (first == null || Math.min(gap1, gap2) < minMillis) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Custom drift cron interval must be at least " + minCustomIntervalMinutes + " minutes");
            }
        } catch (ParseException e) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "A valid Quartz cron expression is required when driftScheduleMode is CUSTOM");
        }
    }
}
