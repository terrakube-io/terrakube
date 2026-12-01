package io.terrakube.api.rs.checks.organization;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.checks.membership.MembershipService;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Optional;

@SecurityCheck(TeamManageExecutionSettings.RULE)
public class TeamManageExecutionSettings extends OperationCheck<Organization> {
    public static final String RULE = "team manage organization execution settings";

    @Autowired
    MembershipService membershipService;

    @Override
    public boolean ok(Organization organization, RequestScope scope, Optional<ChangeSpec> changes) {
        return membershipService.checkTeamPermission(scope.getUser(), organization.getTeam(),
                team -> "admin".equalsIgnoreCase(team.getRole()));
    }
}
