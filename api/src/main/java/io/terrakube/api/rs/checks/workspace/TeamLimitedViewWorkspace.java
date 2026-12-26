package io.terrakube.api.rs.checks.workspace;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.workspace.Workspace;

import java.util.Optional;

/** Any workspace access entry lets its team see the workspace, whatever rights the entry grants. */
@Slf4j
@SecurityCheck(TeamLimitedViewWorkspace.RULE)
public class TeamLimitedViewWorkspace extends OperationCheck<Workspace> {

    public static final String RULE = "team limited view workspace";

    @Autowired
    MembershipService membershipService;

    @Override
    public boolean ok(Workspace workspace, RequestScope requestScope, Optional<ChangeSpec> optional) {
        log.debug("team limited view workspace {}", workspace.getId());
        return membershipService.checkLimitedMembership(requestScope.getUser(), workspace.getAccess());
    }
}
