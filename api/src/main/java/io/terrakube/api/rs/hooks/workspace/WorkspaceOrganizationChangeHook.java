package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class WorkspaceOrganizationChangeHook implements LifeCycleHook<Workspace> {
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        Object original = changes.map(ChangeSpec::getOriginal).orElse(null);
        if (!(original instanceof Organization source) || workspace.getOrganization() == null) {
            throw new IllegalArgumentException("The original and destination organizations are required");
        }
        Organization target = workspace.getOrganization();
        guard.lockOrganizations(source, target);
        Project project = workspace.getProject();
        if (workspace.isInheritExecutionMode() && (project == null || project.getDefaultExecutionMode() == null)) {
            ExecutionMode before = guard.currentMode(source);
            ExecutionMode after = guard.currentMode(target);
            if (before != after) {
                guard.ensureNoActiveWorkspaceRuns(workspace, scope);
            }
        }
    }
}
