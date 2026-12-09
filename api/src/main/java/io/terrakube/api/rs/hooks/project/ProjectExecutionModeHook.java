package io.terrakube.api.rs.hooks.project;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.project.Project;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class ProjectExecutionModeHook implements LifeCycleHook<Project> {
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Project project, RequestScope scope,
            Optional<ChangeSpec> changes) {
        guard.lockOrganization(project.getOrganization());
        String original = changes.map(ChangeSpec::getOriginal).map(Object::toString).orElse(null);
        String fallback = guard.currentMode(project.getOrganization()).name();
        String before = original == null ? fallback : original;
        String after = project.getDefaultExecutionMode() == null ? fallback : project.getDefaultExecutionMode();
        if (!before.equals(after)) {
            guard.projectModeChange(project);
        }
    }
}
