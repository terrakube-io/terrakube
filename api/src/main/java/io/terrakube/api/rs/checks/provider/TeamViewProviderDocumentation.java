package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import io.terrakube.api.rs.provider.implementation.Version;

import java.util.Optional;

/**
 * Members of a team of the owning organization may read a documentation set, unless its version is removed: removed
 * versions are no longer offered, and neither is their documentation (FR-040).
 */
@SecurityCheck(TeamViewProviderDocumentation.RULE)
public class TeamViewProviderDocumentation extends OperationCheck<ProviderDocumentation> {

    public static final String RULE = "team view provider documentation";

    private final AuthenticatedUser authenticatedUser;

    private final MembershipService membershipService;

    public TeamViewProviderDocumentation(AuthenticatedUser authenticatedUser, MembershipService membershipService) {
        this.authenticatedUser = authenticatedUser;
        this.membershipService = membershipService;
    }

    @Override
    public boolean ok(ProviderDocumentation documentation, RequestScope requestScope, Optional<ChangeSpec> optional) {
        return documentation != null && mayRead(documentation.getVersion(), requestScope, authenticatedUser, membershipService);
    }

    static boolean mayRead(Version version, RequestScope requestScope, AuthenticatedUser authenticatedUser,
                           MembershipService membershipService) {
        if (version == null || version.getStatus() == VersionStatus.removed || version.getProvider() == null
                || version.getProvider().getOrganization() == null) {
            return false;
        }
        return authenticatedUser.isSuperUser(requestScope.getUser()) || membershipService.checkMembership(
                requestScope.getUser(), version.getProvider().getOrganization().getTeam());
    }
}
