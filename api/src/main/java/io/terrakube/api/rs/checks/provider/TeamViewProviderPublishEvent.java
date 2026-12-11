package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/** Members of a team of the owning organization, and superusers, may read this. */
@Slf4j
@SecurityCheck(TeamViewProviderPublishEvent.RULE)
public class TeamViewProviderPublishEvent extends OperationCheck<ProviderPublishEvent> {

    public static final String RULE = "team view provider publish event";

    private final AuthenticatedUser authenticatedUser;

    private final MembershipService membershipService;

    public TeamViewProviderPublishEvent(AuthenticatedUser authenticatedUser, MembershipService membershipService) {
        this.authenticatedUser = authenticatedUser;
        this.membershipService = membershipService;
    }

    @Override
    public boolean ok(ProviderPublishEvent entity, RequestScope requestScope, Optional<ChangeSpec> optional) {
        if (entity == null || entity.getOrganization() == null) {
            return false;
        }
        log.debug("team view provider publish event {}", entity.getId());
        return authenticatedUser.isSuperUser(requestScope.getUser())
                || membershipService.checkMembership(requestScope.getUser(), entity.getOrganization().getTeam());
    }
}
