package io.terrakube.api.rs.hooks.policy;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.policy.PolicySet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.UUID;

@Slf4j
public class PolicySetManageHook implements LifeCycleHook<PolicySet> {

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase, PolicySet policySet, RequestScope requestScope,
            Optional<ChangeSpec> optional) {
        if (transactionPhase != LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.CREATE && operation != LifeCycleHookBinding.Operation.UPDATE) {
            return;
        }
        validatePolicySetRelationships(policySet);
    }

    private void validatePolicySetRelationships(PolicySet policySet) {
        UUID orgId = policySet.getOrganization() != null ? policySet.getOrganization().getId() : null;
        if (policySet.getVcs() != null) {
            UUID vcsOrgId = policySet.getVcs().getOrganization() != null
                    ? policySet.getVcs().getOrganization().getId()
                    : null;
            if (orgId == null || vcsOrgId == null || !orgId.equals(vcsOrgId)) {
                throw new PolicySetManagementException(HttpStatus.FORBIDDEN.value(),
                        "VCS does not belong to the policy set organization");
            }
        }
        if (policySet.getNotificationConfiguration() != null) {
            UUID notificationOrgId = policySet.getNotificationConfiguration().getOrganization() != null
                    ? policySet.getNotificationConfiguration().getOrganization().getId()
                    : null;
            if (orgId == null || notificationOrgId == null || !orgId.equals(notificationOrgId)) {
                throw new PolicySetManagementException(HttpStatus.FORBIDDEN.value(),
                        "Notification configuration does not belong to the policy set organization");
            }
        }
    }
}
