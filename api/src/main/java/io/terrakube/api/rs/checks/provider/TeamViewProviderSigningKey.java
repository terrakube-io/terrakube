package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/** Members of a team of the owning organization, and superusers, may read this. */
@Slf4j
@SecurityCheck(TeamViewProviderSigningKey.RULE)
public class TeamViewProviderSigningKey extends OperationCheck<ProviderSigningKey> {

    public static final String RULE = "team view provider signing key";

    private final AuthenticatedUser authenticatedUser;

    private final MembershipService membershipService;

    public TeamViewProviderSigningKey(AuthenticatedUser authenticatedUser, MembershipService membershipService) {
        this.authenticatedUser = authenticatedUser;
        this.membershipService = membershipService;
    }

    @Override
    public boolean ok(ProviderSigningKey entity, RequestScope requestScope, Optional<ChangeSpec> optional) {
        if (entity == null || entity.getOrganization() == null) {
            return false;
        }
        log.debug("team view provider signing key {}", entity.getId());
        return authenticatedUser.isSuperUser(requestScope.getUser())
                || membershipService.checkMembership(requestScope.getUser(), entity.getOrganization().getTeam());
    }
}
