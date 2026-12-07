package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.core5.http.HttpStatus;
import org.quartz.CronExpression;
import org.quartz.SchedulerException;

import java.text.ParseException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Optional;

/**
 * Validates per-workspace drift detection schedule settings during {@code PRECOMMIT} and
 * synchronizes Quartz custom drift triggers (plus auto-pause reset) during {@code POSTCOMMIT}.
 */
@Slf4j
@AllArgsConstructor
public class WorkspaceDriftScheduleHook implements LifeCycleHook<Workspace> {

    private final ScheduleJobService scheduleJobService;
    private final WorkspaceRepository workspaceRepository;

    @Override
    public void execute(
            LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase,
            Workspace workspace,
            RequestScope requestScope,
            Optional<ChangeSpec> changeSpec) {
        if (workspace == null) {
            return;
        }
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
            if (operation == LifeCycleHookBinding.Operation.CREATE
                    || operation == LifeCycleHookBinding.Operation.UPDATE) {
                validateDriftConfig(workspace);
            }
            return;
        }

        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
            syncDriftSchedule(operation, workspace, changeSpec);
        }
    }

    private void validateDriftConfig(Workspace workspace) {
        if (workspace.getDriftTimezone() != null && !workspace.getDriftTimezone().isBlank()) {
            try {
                ZoneId.of(workspace.getDriftTimezone());
            } catch (DateTimeException e) {
                throw new WorkspaceManagementException(HttpStatus.SC_BAD_REQUEST,
                        "Invalid driftTimezone: " + workspace.getDriftTimezone());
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

    private void syncDriftSchedule(
            LifeCycleHookBinding.Operation operation,
            Workspace workspace,
            Optional<ChangeSpec> changeSpec) {
        if (workspace.getId() == null) {
            return;
        }
        String workspaceId = workspace.getId().toString();
        try {
            if (operation == LifeCycleHookBinding.Operation.DELETE || workspace.isDeleted()) {
                scheduleJobService.deleteWorkspaceDriftTrigger(workspaceId);
                return;
            }

            if (operation == LifeCycleHookBinding.Operation.UPDATE) {
                scheduleJobService.deleteWorkspaceDriftTrigger(workspaceId);
                boolean isDeleteChange = changeSpec.isPresent() && "deleted".equals(changeSpec.get().getFieldName());
                if (!isDeleteChange && workspace.isDriftDetectionEnabled()
                        && Boolean.TRUE.equals(workspace.getDriftAutoPaused())) {
                    workspaceRepository.resetDriftFailures(workspace.getId());
                }
            }

            if (workspace.isDriftDetectionEnabled()
                    && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM) {
                scheduleJobService.createWorkspaceDriftTrigger(
                        workspaceId,
                        workspace.getDriftCron(),
                        workspace.getDriftTimezone());
            }
        } catch (ParseException | SchedulerException e) {
            log.error("Failed to synchronize custom drift trigger for workspace {}: {}", workspaceId, e.getMessage(), e);
        }
    }
}
