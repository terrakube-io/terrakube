package io.terrakube.api.rs.hooks.project;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.hooks.ExecutionAgentValidation;
import io.terrakube.api.rs.hooks.ExecutionAgentAssignment;
import io.terrakube.api.rs.project.Project;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class ProjectExecutionSettingsHook implements LifeCycleHook<Project> {
    private final ExecutionAgentAssignment assignment;
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Project project, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (phase == TransactionPhase.PREFLUSH) {
            assignment.validate(project.getOrganization(), project.getDefaultAgent());
            if (operation == Operation.UPDATE && !project.isInheritAgent()) {
                guard.projectAgentChange(project);
            }
        } else {
            ExecutionAgentValidation.validate(project.getOrganization(), project.getDefaultAgent());
        }
    }
}
