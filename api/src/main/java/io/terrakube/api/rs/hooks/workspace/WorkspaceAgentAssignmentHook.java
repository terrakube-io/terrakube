package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.hooks.ExecutionAgentAssignment;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class WorkspaceAgentAssignmentHook implements LifeCycleHook<Workspace> {
    private final ExecutionAgentAssignment assignment;
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        validateAgent(workspace);
        if (operation == Operation.UPDATE && !workspace.isInheritAgent()) {
            guard.workspaceAgentChange(workspace, scope);
        }
    }

    void validateAgent(Workspace workspace) {
        if (workspace.getAgent() != null
                && (workspace.getOrganization() == null || workspace.getOrganization().getId() == null
                || workspace.getAgent().getOrganization() == null
                || !workspace.getOrganization().getId().equals(workspace.getAgent().getOrganization().getId()))) {
            throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                    "Agent does not belong to the workspace organization");
        }
        assignment.validate(workspace.getOrganization(), workspace.getAgent());
    }
}
