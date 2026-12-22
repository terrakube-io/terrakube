package io.terrakube.api.rs.hooks.workspace;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.RequestAttributes;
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
import org.quartz.SchedulerException;

import java.text.ParseException;
import java.util.Optional;

/**
 * Synchronizes Quartz custom drift triggers and auto-pause failure resets during {@code POSTCOMMIT}.
 * Configuration validation runs in {@link WorkspaceDriftConfigValidationHook} during {@code PRECOMMIT}.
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
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
            // Elide invokes the field hook once per changed schedule attribute in a PATCH.
            RequestAttributes request = RequestContextHolder.getRequestAttributes();
            if (request != null && operation == LifeCycleHookBinding.Operation.UPDATE && workspace.getId() != null) {
                String key = WorkspaceDriftScheduleHook.class.getName() + "." + workspace.getId();
                if (request.getAttribute(key, RequestAttributes.SCOPE_REQUEST) != null) {
                    return;
                }
                request.setAttribute(key, Boolean.TRUE, RequestAttributes.SCOPE_REQUEST);
            }
            syncDriftSchedule(operation, workspace, changeSpec);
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
                boolean isDeleteChange = changeSpec.isPresent() && "deleted".equals(changeSpec.get().getFieldName());
                if (!isDeleteChange && workspace.isDriftDetectionEnabled()
                        && workspace.isDriftAutoPaused()) {
                    workspaceRepository.resetDriftFailures(workspace.getId());
                }
            }

            if (workspace.isDriftDetectionEnabled()
                    && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM) {
                scheduleJobService.createWorkspaceDriftTrigger(
                        workspaceId,
                        workspace.getDriftCron(),
                        workspace.getDriftTimezone());
            } else {
                scheduleJobService.deleteWorkspaceDriftTrigger(workspaceId);
            }
        } catch (ParseException | SchedulerException e) {
            log.error("Failed to synchronize custom drift trigger for workspace {}: {}", workspaceId, e.getMessage(), e);
        }
    }
}
