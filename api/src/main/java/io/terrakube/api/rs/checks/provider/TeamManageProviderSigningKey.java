package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/** Signing keys are managed by the same teams that manage providers. */
@Slf4j
@SecurityCheck(TeamManageProviderSigningKey.RULE)
public class TeamManageProviderSigningKey extends OperationCheck<ProviderSigningKey> {

    public static final String RULE = "team manage provider signing key";

    private final MembershipService membershipService;

    private final RbacService rbacService;

    public TeamManageProviderSigningKey(MembershipService membershipService, RbacService rbacService) {
        this.membershipService = membershipService;
        this.rbacService = rbacService;
    }

    @Override
    public boolean ok(ProviderSigningKey key, RequestScope requestScope, Optional<ChangeSpec> optional) {
        if (key == null || key.getOrganization() == null) {
            return false;
        }
        log.debug("team manage provider signing key {}", key.getId());
        return membershipService.checkTeamPermission(requestScope.getUser(), key.getOrganization().getTeam(),
                rbacService::canManageProvider);
    }
}
