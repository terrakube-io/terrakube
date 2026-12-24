package io.terrakube.api.plugin.security.drift;

import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Authorization gate for on-demand workspace drift check triggers and auto-pause resumes.
 * Fails closed on missing/invalid authentication, rejects all internal machine tokens via
 * {@link InternalTokenClassifier}, verifies workspace organization membership before evaluating
 * team/project/workspace permissions, and allows superusers or org/project/workspace members with
 * appropriate rights.
 */
@Slf4j
@Service("workspaceDriftAccessService")
public class WorkspaceDriftAccessService {

    private final TeamRepository teamRepository;
    private final WorkspaceRepository workspaceRepository;
    private final RbacService rbacService;
    private final TeamTokenService teamTokenService;
    private final String instanceOwner;

    public WorkspaceDriftAccessService(
            TeamRepository teamRepository,
            WorkspaceRepository workspaceRepository,
            RbacService rbacService,
            TeamTokenService teamTokenService,
            @Value("${io.terrakube.owner}") String instanceOwner) {
        this.teamRepository = teamRepository;
        this.workspaceRepository = workspaceRepository;
        this.rbacService = rbacService;
        this.teamTokenService = teamTokenService;
        this.instanceOwner = instanceOwner;
    }

    @Transactional(readOnly = true)
    public boolean hasDriftCheckPermission(Authentication authentication, String organizationId, String workspaceId) {
        return hasWorkspacePermission(authentication, organizationId, workspaceId, true);
    }

    @Transactional(readOnly = true)
    public boolean hasDriftManagePermission(Authentication authentication, String organizationId, String workspaceId) {
        return hasWorkspacePermission(authentication, organizationId, workspaceId, false);
    }

    private boolean hasWorkspacePermission(
            Authentication authentication,
            String organizationId,
            String workspaceId,
            boolean check) {
        if (!(authentication instanceof JwtAuthenticationToken principalJwt)) {
            return false;
        }

        InternalTokenType tokenType = InternalTokenClassifier.classify(principalJwt.getTokenAttributes());
        if (tokenType != InternalTokenType.NOT_INTERNAL) {
            log.warn("Internal token ({}) denied access to workspace drift endpoint for workspace {}",
                    tokenType, workspaceId);
            return false;
        }

        UUID orgUuid;
        UUID wsUuid;
        try {
            orgUuid = UUID.fromString(organizationId);
            wsUuid = UUID.fromString(workspaceId);
        } catch (IllegalArgumentException _) {
            return false;
        }

        List<String> groups = teamTokenService.getCurrentGroups(principalJwt);
        if (groups == null || groups.isEmpty()) {
            return false;
        }

        Optional<Workspace> workspaceOptional = workspaceRepository.findById(wsUuid);
        if (workspaceOptional.isEmpty()) {
            return false;
        }
        Workspace workspace = workspaceOptional.get();
        if (workspace.getOrganization() == null || !orgUuid.equals(workspace.getOrganization().getId())) {
            return false;
        }

        if (instanceOwner != null && !instanceOwner.isBlank() && groups.contains(instanceOwner)) {
            return true;
        }

        return hasGrant(workspace, orgUuid, groups, check);
    }

    private boolean hasGrant(Workspace workspace, UUID orgUuid, List<String> groups, boolean check) {
        boolean unattended = workspace.isDriftAutoRemediate() && !workspace.isRequireApproveToApply();
        if (teamRepository.findAllByOrganizationIdAndNameIn(orgUuid, groups).stream()
                .anyMatch(team -> allows(team, check, unattended))) {
            return true;
        }
        if (workspace.getAccess() != null && workspace.getAccess().stream()
                .anyMatch(access -> groups.contains(access.getName()) && allows(access, check, unattended))) {
            return true;
        }
        return workspace.getProject() != null && workspace.getProject().getProjectAccess() != null
                && workspace.getProject().getProjectAccess().stream()
                        .anyMatch(access -> groups.contains(access.getName()) && allows(access, check, unattended));
    }

    private boolean allows(Team grant, boolean check, boolean unattended) {
        if (!check) {
            return rbacService.canManageWorkspace(grant);
        }
        return rbacService.canPlanJob(grant) && (!unattended || rbacService.canApproveJob(grant));
    }

    private boolean allows(Access grant, boolean check, boolean unattended) {
        if (!check) {
            return rbacService.canManageWorkspace(grant);
        }
        return rbacService.canPlanJob(grant) && (!unattended || rbacService.canApproveJob(grant));
    }

    private boolean allows(ProjectAccess grant, boolean check, boolean unattended) {
        if (!check) {
            return rbacService.canManageWorkspace(grant);
        }
        return rbacService.canPlanJob(grant) && (!unattended || rbacService.canApproveJob(grant));
    }
}
