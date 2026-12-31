package io.terrakube.api.rs.hooks.policy;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.policy.PolicyAttachment;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

import java.util.Optional;

@RequiredArgsConstructor
public class PolicyAttachmentManageHook implements LifeCycleHook<PolicyAttachment> {

    private final AuthenticatedUser authenticatedUser;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase phase, PolicyAttachment attachment,
            RequestScope scope, Optional<ChangeSpec> changes) {
        if (phase != LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.CREATE && operation != LifeCycleHookBinding.Operation.UPDATE) {
            return;
        }
        // Elide can check update permissions while setting relationships on a new attachment.
        // Require a separately authorised delete and create when changing an existing scope.
        if (operation == LifeCycleHookBinding.Operation.UPDATE
                && !(scope instanceof com.yahoo.elide.core.RequestScope request && request.isNewResource(attachment))
                && !authenticatedUser.isSuperUser(scope.getUser())) {
            throw new PolicySetManagementException(HttpStatus.FORBIDDEN.value(),
                    "Replace a policy attachment to change its policy set or target");
        }
        // Check the final relationships, including writes by superusers.
        var policy = attachment.getPolicySet();
        if (policy == null || !attachment.belongsTo(policy.getOrganization())) {
            throw new PolicySetManagementException(HttpStatus.FORBIDDEN.value(),
                    "Policy attachments require one target in the policy set organization");
        }
    }
}
