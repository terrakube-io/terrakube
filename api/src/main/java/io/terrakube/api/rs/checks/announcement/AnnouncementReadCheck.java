package io.terrakube.api.rs.checks.announcement;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.User;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.announcement.Announcement;
import io.terrakube.api.rs.announcement.AnnouncementScope;
import io.terrakube.api.rs.checks.membership.MembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Optional;

@Slf4j
@RequiredArgsConstructor
@SecurityCheck(AnnouncementReadCheck.RULE)
public class AnnouncementReadCheck extends OperationCheck<Announcement> {

    public static final String RULE = "announcement read check";

    private final AuthenticatedUser authenticatedUser;
    private final MembershipService membershipService;
    private final GroupService groupService;
    private final RbacService rbacService;

    @Override
    public boolean ok(Announcement announcement, RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        if (announcement == null || requestScope == null) {
            return false;
        }
        User user = requestScope.getUser();
        if (AnnouncementCheckSupport.isInternalOrUnauthenticated(user)) {
            return false;
        }
        if (authenticatedUser.isSuperUser(user)) {
            return true;
        }
        Instant now = Instant.now();
        // Non-admins only read already-published announcements so unpublished drafts or future notices
        // stay hidden at the API layer; newly active banners surface on the UI's 60s poll or tab focus.
        if (announcement.getScope() == AnnouncementScope.GLOBAL) {
            return isCurrentlyPublished(announcement, now);
        }
        if (announcement.getScope() == AnnouncementScope.ORGANIZATION) {
            Organization org = announcement.getOrganization();
            if (org == null) {
                return false;
            }
            if (membershipService.checkTeamPermission(user, org.getTeam(), rbacService::canManageAnnouncements)) {
                return true;
            }
            boolean isOrgMember = membershipService.checkMembership(user, org.getTeam())
                    || groupService.isMemberWithLimitedAccessV2(user, org)
                    || groupService.isMemberWithProjectAccess(user, org);
            return isOrgMember && isCurrentlyPublished(announcement, now);
        }
        return false;
    }

    private static boolean isCurrentlyPublished(Announcement announcement, Instant now) {
        if (!announcement.isActive()) {
            return false;
        }
        if (announcement.getStartsAt() != null && announcement.getStartsAt().isAfter(now)) {
            return false;
        }
        return announcement.getEndsAt() == null || announcement.getEndsAt().isAfter(now);
    }
}
