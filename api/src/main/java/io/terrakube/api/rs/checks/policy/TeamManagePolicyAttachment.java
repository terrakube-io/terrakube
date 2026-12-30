package io.terrakube.api.rs.checks.policy;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.policy.PolicyAttachment;
import io.terrakube.api.rs.team.Team;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Optional;

@Slf4j
@SecurityCheck(TeamManagePolicyAttachment.RULE)
public class TeamManagePolicyAttachment extends OperationCheck<PolicyAttachment> {

    public static final String RULE = "team manage policy attachment";

    @Autowired
    AuthenticatedUser authenticatedUser;

    @Autowired
    MembershipService membershipService;

    @Autowired
    RbacService rbacService;

    @Override
    public boolean ok(PolicyAttachment attachment, RequestScope requestScope, Optional<ChangeSpec> optional) {
        if (attachment == null) {
            return false;
        }
        log.debug("team manage policy attachment {}", attachment.getId());
        if (authenticatedUser.isSuperUser(requestScope.getUser())) {
            return true;
        }
        var policy = attachment.getPolicySet();
        if (policy == null || !attachment.belongsTo(policy.getOrganization())) {
            return false;
        }
        var user = requestScope.getUser();
        List<Team> teams = policy.getOrganization().getTeam();
        if (!membershipService.checkTeamPermission(user, teams, rbacService::canManagePolicies)) {
            return false;
        }
        if (membershipService.checkTeamPermission(user, teams, rbacService::canManageWorkspace)) {
            return true;
        }
        // Only a direct workspace attachment can use scoped workspace grants.
        var workspace = attachment.getWorkspace();
        if (workspace == null) {
            return false;
        }
        return membershipService.checkAccessPermission(user, workspace.getAccess(), rbacService::canManageWorkspace)
                || (workspace.getProject() != null && membershipService.checkProjectMembership(user,
                        workspace.getProject().getProjectAccess(), rbacService::canManageWorkspace));
    }
}
