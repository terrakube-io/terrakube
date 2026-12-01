package io.terrakube.api.rs.hooks.organization;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.ExecutionAgentValidation;

import java.util.Optional;

public class OrganizationExecutionSettingsHook implements LifeCycleHook<Organization> {
    @Override
    public void execute(Operation operation, TransactionPhase phase, Organization organization, RequestScope scope,
            Optional<ChangeSpec> changes) {
        ExecutionAgentValidation.validate(organization, organization.getDefaultAgent());
    }
}
