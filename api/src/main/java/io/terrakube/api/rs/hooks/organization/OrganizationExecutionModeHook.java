package io.terrakube.api.rs.hooks.organization;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class OrganizationExecutionModeHook implements LifeCycleHook<Organization> {
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Organization organization, RequestScope scope,
            Optional<ChangeSpec> changes) {
        guard.lockOrganization(organization);
        if (changes.isEmpty()) {
            guard.organizationModeChange(organization);
            return;
        }
        Object original = changes.get().getOriginal();
        ExecutionMode before = original == null ? ExecutionMode.remote : ExecutionMode.valueOf(original.toString());
        ExecutionMode after = organization.getExecutionMode() == null ? ExecutionMode.remote : organization.getExecutionMode();
        if (before != after) {
            guard.organizationModeChange(organization);
        }
    }
}
