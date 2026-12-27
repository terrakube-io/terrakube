package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.springframework.http.HttpStatus;
import org.quartz.CronExpression;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.Instant;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Validates workspace drift schedule configuration ({@code driftTimezone}, {@code driftCron}, and
 * approval-gated {@code driftAutoRemediate}) on {@code CREATE} and {@code UPDATE} before commit so
 * invalid values return {@code 400 Bad Request}.
 */
@Component
public class WorkspaceDriftConfigValidationHook implements LifeCycleHook<Workspace> {

    public static final int DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES = 15;

    private final int minCustomIntervalMinutes;
    private final TemplateRepository templateRepository;

    public WorkspaceDriftConfigValidationHook() {
        this(DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES, null);
    }

    public WorkspaceDriftConfigValidationHook(int minCustomIntervalMinutes) {
        this(minCustomIntervalMinutes, null);
    }

    @Autowired
    public WorkspaceDriftConfigValidationHook(
            @Value("${io.terrakube.workspace.drift.minCustomIntervalMinutes:"
                    + DEFAULT_MIN_CUSTOM_INTERVAL_MINUTES + "}") int minCustomIntervalMinutes,
            TemplateRepository templateRepository) {
        this.minCustomIntervalMinutes = minCustomIntervalMinutes;
        this.templateRepository = templateRepository;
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
        validateTimezone(workspace.getDriftTimezone());
        validateSchedule(workspace);
        if (workspace.isDriftDetectionEnabled() && workspace.isDriftAutoRemediate()
                && (workspace.isRequireApproveToApply() || (workspace.getDefaultTemplate() != null
                        && !workspace.getDefaultTemplate().isBlank()))) {
            validateApprovalTemplate(workspace);
        }
    }

    private static void validateTimezone(String timezone) {
        if (timezone != null) {
            if (timezone.isBlank()) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "driftTimezone must not be blank");
            }
            try {
                ZoneId.of(timezone);
            } catch (DateTimeException _) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Invalid driftTimezone: " + timezone);
            }
        }
    }

    private void validateSchedule(Workspace workspace) {
        if (workspace.isDriftDetectionEnabled()
                && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM) {
            String rawCron = workspace.getDriftCron();
            String cron = rawCron != null ? rawCron.trim() : null;
            if (cron == null || cron.isBlank() || !CronExpression.isValidExpression(cron)) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "A valid Quartz cron expression is required when driftScheduleMode is CUSTOM");
            }
            workspace.setDriftCron(cron);
            validateMinimumInterval(cron, workspace.getDriftTimezone());
        }
    }

    private void validateApprovalTemplate(Workspace workspace) {
        String templateRef = workspace.getDefaultTemplate();
        if (templateRef == null || templateRef.isBlank()) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "driftAutoRemediate with requireApproveToApply requires a defaultTemplate containing an approval step with a team");
        }
        if (templateRepository == null) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(), "Cannot validate remediation template");
        }
        UUID templateId;
        try {
            templateId = UUID.fromString(templateRef.trim());
        } catch (IllegalArgumentException _) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Invalid defaultTemplate for drift auto-remediation: " + templateRef);
        }
        Optional<Template> template = templateRepository.findById(templateId)
                .filter(t -> workspace.getOrganization() == null
                        || (t.getOrganization() != null
                                && workspace.getOrganization().getId().equals(t.getOrganization().getId())));
        if (template.isEmpty() || !TclService.isValidAutoRemediateFlow(template.get().getTcl(), workspace.isRequireApproveToApply())) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "driftAutoRemediate with requireApproveToApply requires a defaultTemplate containing an approval step with a team");
        }
    }

    private void validateMinimumInterval(String cron, String timezone) {
        if (minCustomIntervalMinutes <= 0) {
            return;
        }
        try {
            CronExpression expression = new CronExpression(cron);
            String resolvedZone = (timezone != null && !timezone.isBlank()) ? timezone : "UTC";
            ZoneId zone = ZoneId.of(resolvedZone);
            expression.setTimeZone(java.util.TimeZone.getTimeZone(zone));

            Instant firstFuture = nextFire(expression, Instant.now());
            if (firstFuture == null) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Custom drift cron must have valid future fire times");
            }

            // Sample every gap across a full 24h window in the workspace timezone so irregular crons
            // such as "0 0,20,40,41 * * * ?" are rejected deterministically regardless of save time.
            ZonedDateTime referenceStart = LocalDate.of(2026, 1, 1).atStartOfDay(zone).minusSeconds(1);
            Instant cursor = nextFire(expression, referenceStart.toInstant());
            if (cursor == null) {
                cursor = firstFuture;
            }
            Instant windowEnd = cursor.plus(Duration.ofDays(1));
            Duration minimum = Duration.ofMinutes(minCustomIntervalMinutes);
            int samples = 0;
            while (cursor.isBefore(windowEnd) && samples < 200) {
                Instant next = nextFire(expression, cursor);
                if (next == null) {
                    break;
                }
                if (Duration.between(cursor, next).compareTo(minimum) < 0) {
                    throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                            "Custom drift cron interval must be at least " + minCustomIntervalMinutes + " minutes");
                }
                cursor = next;
                samples++;
            }
        } catch (ParseException _) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "A valid Quartz cron expression is required when driftScheduleMode is CUSTOM");
        }
    }

    private static Instant nextFire(CronExpression expression, Instant after) {
        var next = expression.getNextValidTimeAfter(java.util.Date.from(after));
        return next == null ? null : next.toInstant();
    }
}
