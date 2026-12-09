package io.terrakube.api.plugin.vcs.discovery;

import java.util.List;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.yahoo.elide.core.security.User;

import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;

@Service
public class VcsRepositoryAccessService {

    private final TeamRepository teamRepository;

    private final VcsRepository vcsRepository;

    private final RbacService rbacService;

    private final GroupService groupService;

    public VcsRepositoryAccessService(TeamRepository teamRepository, VcsRepository vcsRepository,
            RbacService rbacService, GroupService groupService) {
        this.teamRepository = teamRepository;
        this.vcsRepository = vcsRepository;
        this.rbacService = rbacService;
        this.groupService = groupService;
    }

    @Transactional
    public boolean hasViewPermission(Authentication authentication, String vcsId) {
        return hasPermission(authentication, vcsId, true);
    }

    /** Connecting a VCS through OAuth is for the people who manage VCS connections in its organization. */
    @Transactional
    public boolean hasManagePermission(Authentication authentication, String vcsId) {
        return hasPermission(authentication, vcsId, false);
    }

    private boolean hasPermission(Authentication authentication, String vcsId, boolean workspaceManagersToo) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            return false;
        }

        // Listing the repositories of a connection is for the people who manage it, never for an internal token
        if (InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }

        UUID id;
        try {
            id = UUID.fromString(vcsId);
        } catch (IllegalArgumentException e) {
            return false;
        }
        Vcs vcs = vcsRepository.findById(id).orElse(null);
        if (vcs == null || vcs.getOrganization() == null) {
            return false;
        }

        // Effective groups: a federated token acts as its Federated credentials, not as its groups claim
        List<String> groupNames = List.copyOf(groupService.getEffectiveGroups(new User(jwt)));
        if (groupNames.isEmpty()) {
            return false;
        }

        List<Team> teams = teamRepository.findAllByOrganizationIdAndNameIn(vcs.getOrganization().getId(),
                groupNames);
        for (Team team : teams) {
            if (rbacService.canManageVcs(team) || (workspaceManagersToo && rbacService.canManageWorkspace(team))) {
                return true;
            }
        }
        return false;
    }
}
