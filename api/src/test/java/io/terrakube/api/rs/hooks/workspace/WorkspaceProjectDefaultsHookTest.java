package io.terrakube.api.rs.hooks.workspace;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.scheduler.workspace.WorkspaceProjectAssignmentWriter;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;

class WorkspaceProjectDefaultsHookTest {
    private final WorkspaceProjectAssignmentWriter projectAssignmentWriter = mock(WorkspaceProjectAssignmentWriter.class);
    private final WorkspaceProjectDefaultsHook hook = new WorkspaceProjectDefaultsHook(projectAssignmentWriter);
    private final RequestScope requestScope = mock(RequestScope.class);

    @Test
    void doesNotApplyOrganizationDefaultWhenOrganizationIsMissing() {
        Workspace workspace = new Workspace();

        execute(workspace);

        verifyNoInteractions(projectAssignmentWriter);
    }

    @Test
    void doesNotApplyOrganizationDefaultWhenOrganizationHasNoId() {
        Workspace workspace = new Workspace();
        workspace.setOrganization(new Organization());

        execute(workspace);

        verifyNoInteractions(projectAssignmentWriter);
    }

    private void execute(Workspace workspace) {
        hook.execute(LifeCycleHookBinding.Operation.CREATE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH, workspace, requestScope, Optional.empty());
    }
}
