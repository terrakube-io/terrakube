package io.terrakube.api.plugin.importer.tfcloud.services;

import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.importer.tfcloud.WorkspaceImportRequest;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.vcs.Vcs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Slf4j
@Service("tfCloudImportAccessService")
public class TfCloudImportAccessService {

    private final OrganizationRepository organizationRepository;
    private final TeamRepository teamRepository;
    private final VcsRepository vcsRepository;
    private final RbacService rbacService;
    private final GroupService groupService;
    private final String instanceOwner;

    public TfCloudImportAccessService(
            OrganizationRepository organizationRepository,
            TeamRepository teamRepository,
            VcsRepository vcsRepository,
            RbacService rbacService,
            GroupService groupService,
            @Value("${io.terrakube.owner:}") String instanceOwner) {
        this.organizationRepository = organizationRepository;
        this.teamRepository = teamRepository;
        this.vcsRepository = vcsRepository;
        this.rbacService = rbacService;
        this.groupService = groupService;
        this.instanceOwner = instanceOwner;
    }

    @Transactional(readOnly = true)
    public boolean canImportWorkspace(Authentication authentication, WorkspaceImportRequest request) {
        if (authentication == null || !(authentication instanceof JwtAuthenticationToken jwt) || request == null) {
            return false;
        }

        UUID targetOrgUuid = parseUuid(request.getOrganizationId());
        if (targetOrgUuid == null) {
            return false;
        }

        Organization targetOrg = organizationRepository.findById(targetOrgUuid).orElse(null);
        if (targetOrg == null) {
            return false;
        }

        List<String> groups = List.copyOf(groupService.getEffectiveGroups(new User(jwt)));
        if (groups.isEmpty()) {
            return false;
        }

        boolean isSuperUser = instanceOwner != null && !instanceOwner.isBlank() && groups.contains(instanceOwner);
        if (!isSuperUser && !hasOrganizationWorkspaceManagePermission(targetOrgUuid, groups)) {
            return false;
        }

        if (request.getVcsId() != null && !request.getVcsId().isBlank()) {
            UUID vcsUuid = parseUuid(request.getVcsId());
            if (vcsUuid == null) {
                return false;
            }
            Vcs vcs = vcsRepository.findById(vcsUuid).orElse(null);
            if (vcs == null
                    || vcs.getOrganization() == null
                    || !targetOrgUuid.equals(vcs.getOrganization().getId())) {
                log.warn("Rejecting TFC workspace import: VCS {} is missing or does not belong to organization {}",
                        vcsUuid, targetOrgUuid);
                return false;
            }
        }

        return true;
    }

    private boolean hasOrganizationWorkspaceManagePermission(UUID organizationId, List<String> groups) {
        List<Team> teams = teamRepository.findAllByOrganizationIdAndNameIn(organizationId, groups);
        return teams.stream().anyMatch(rbacService::canManageWorkspace);
    }

    private UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
