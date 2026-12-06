package io.terrakube.api.rs.hooks.organization;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.ExecutionAgentValidation;
import io.terrakube.api.rs.hooks.ExecutionAgentAssignment;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class OrganizationExecutionSettingsHook implements LifeCycleHook<Organization> {
    private final ExecutionAgentAssignment assignment;
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Organization organization, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (phase == TransactionPhase.PREFLUSH) {
            assignment.validate(organization, organization.getDefaultAgent());
            if (operation == Operation.UPDATE) {
                guard.organizationAgentChange(organization);
            }
        } else {
            ExecutionAgentValidation.validate(organization, organization.getDefaultAgent());
        }
    }
}
