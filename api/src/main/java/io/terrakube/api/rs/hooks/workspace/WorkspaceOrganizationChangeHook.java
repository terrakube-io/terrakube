package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class WorkspaceOrganizationChangeHook implements LifeCycleHook<Workspace> {

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        Object original = changes.map(ChangeSpec::getOriginal).orElse(null);
        if (!(original instanceof Organization source) || workspace.getOrganization() == null) {
            throw new IllegalArgumentException("The original and destination organizations are required");
        }
        Organization target = workspace.getOrganization();
        if (source.getId().equals(target.getId())) {
            return;
        }
        throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                "Move workspaces between organizations using the workspace migration endpoint");
    }
}
