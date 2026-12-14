package io.terrakube.api.plugin.scheduler.drift;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.hooks.workspace.WorkspaceDriftConfigValidationHook;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceDriftConfigValidationHookTest {

    private final WorkspaceDriftConfigValidationHook hook = new WorkspaceDriftConfigValidationHook(15);

    private Workspace customWorkspace(String cron, String timezone) {
        Workspace ws = new Workspace();
        ws.setDriftDetectionEnabled(true);
        ws.setDriftScheduleMode(DriftScheduleMode.CUSTOM);
        ws.setDriftCron(cron);
        ws.setDriftTimezone(timezone);
        return ws;
    }

    @Test
    void rejectsHighFrequencyCustomCronsBelowMinimumInterval() {
        RequestScope scope = Mockito.mock(RequestScope.class);
        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("* * * * * ?", "UTC"),
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class)
                .hasMessageContaining("at least 15 minutes");

        assertThatThrownBy(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("0 */5 * * * ?", "UTC"),
                scope,
                Optional.empty()))
                .isInstanceOf(WorkspaceManagementException.class);
    }

    @Test
    void acceptsCustomCronsMeetingMinimumInterval() {
        RequestScope scope = Mockito.mock(RequestScope.class);
        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("0 0 3 * * ?", "America/New_York"),
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();

        assertThatCode(() -> hook.execute(
                LifeCycleHookBinding.Operation.UPDATE,
                LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                customWorkspace("0 */15 * * * ?", "UTC"),
                scope,
                Optional.empty()))
                .doesNotThrowAnyException();
    }
}
