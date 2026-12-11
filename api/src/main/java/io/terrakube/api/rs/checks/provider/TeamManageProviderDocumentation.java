package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import io.terrakube.api.rs.provider.implementation.Version;

import java.util.Optional;

/** Documentation sets are deleted by the teams that manage providers. */
@SecurityCheck(TeamManageProviderDocumentation.RULE)
public class TeamManageProviderDocumentation extends OperationCheck<ProviderDocumentation> {

    public static final String RULE = "team manage provider documentation";

    private final MembershipService membershipService;

    private final RbacService rbacService;

    public TeamManageProviderDocumentation(MembershipService membershipService, RbacService rbacService) {
        this.membershipService = membershipService;
        this.rbacService = rbacService;
    }

    @Override
    public boolean ok(ProviderDocumentation documentation, RequestScope requestScope, Optional<ChangeSpec> optional) {
        Version version = documentation == null ? null : documentation.getVersion();
        if (version == null || version.getProvider() == null || version.getProvider().getOrganization() == null) {
            return false;
        }
        return membershipService.checkTeamPermission(requestScope.getUser(),
                version.getProvider().getOrganization().getTeam(), rbacService::canManageProvider);
    }
}
