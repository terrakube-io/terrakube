package io.terrakube.api.rs.hooks.project;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.project.Project;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class ProjectOrganizationChangeHook implements LifeCycleHook<Project> {
    private final ExecutionModeGuard guard;
    private final WorkspaceRepository workspaces;
    private final ProjectDefaultReferenceGuard defaultReferenceGuard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Project project, RequestScope scope,
            Optional<ChangeSpec> changes) {
        Object original = changes.map(ChangeSpec::getOriginal).orElse(null);
        if (!(original instanceof Organization source) || project.getOrganization() == null) {
            throw new IllegalArgumentException("The original and destination organizations are required");
        }
        guard.lockOrganizations(source, project.getOrganization());
        defaultReferenceGuard.checkLocked(project, source);
        if (workspaces.countLiveByProject(project.getId().toString()) != 0) {
            throw new WorkspaceManagementException(HttpStatus.CONFLICT.value(),
                    "A project with workspaces cannot be moved to another organization");
        }
    }
}
