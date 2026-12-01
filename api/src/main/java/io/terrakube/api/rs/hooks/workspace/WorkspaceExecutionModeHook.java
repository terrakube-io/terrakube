package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class WorkspaceExecutionModeHook implements LifeCycleHook<Workspace> {
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        String field = changes.map(ChangeSpec::getFieldName).orElse("");
        if (("project".equals(field) && !workspace.isInheritExecutionMode())
                || ("executionMode".equals(field) && workspace.isInheritExecutionMode())) {
            guard.lockOrganization(workspace.getOrganization());
        } else {
            guard.workspaceModeChange(workspace);
        }
    }
}
