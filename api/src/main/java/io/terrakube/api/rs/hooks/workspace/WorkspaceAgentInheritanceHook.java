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
public class WorkspaceAgentInheritanceHook implements LifeCycleHook<Workspace> {
    private final ExecutionModeGuard guard;
    private final WorkspaceAgentAssignmentHook agentAssignment;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (operation == Operation.UPDATE && phase == TransactionPhase.PREFLUSH) {
            if (!workspace.isInheritAgent()) {
                agentAssignment.validateAgent(workspace);
            }
            guard.workspaceAgentChange(workspace, scope);
        }
    }
}
