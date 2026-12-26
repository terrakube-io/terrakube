package io.terrakube.api.rs.checks.project;

import com.yahoo.elide.core.security.User;

import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.repository.ProjectRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.UUID;

/** A policy filter can reveal project membership without loading any project through Elide. */
@Component
@RequiredArgsConstructor
public class PolicyProjectAccess {
    private final ProjectRepository projects;
    private final AuthenticatedUser authenticatedUser;
    private final GroupService groupService;
    private final RbacService rbacService;

    @Transactional(readOnly = true)
    public boolean canReadAll(User user, Set<UUID> ids) {
        if (authenticatedUser.isSuperUser(user)) {
            return true;
        }
        var groups = groupService.getEffectiveGroups(user);
        var targets = projects.findAllById(ids);
        return targets.size() == ids.size() && targets.stream().allMatch(project ->
                ProjectVisibility.visible(project.getOrganization(), project.getProjectAccess(), groups, rbacService));
    }
}
