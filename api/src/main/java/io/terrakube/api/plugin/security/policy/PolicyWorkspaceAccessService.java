package io.terrakube.api.plugin.security.policy;

import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service("policyWorkspaceAccessService")
public class PolicyWorkspaceAccessService {

    private final TeamRepository teamRepository;
    private final WorkspaceRepository workspaceRepository;
    private final RbacService rbacService;
    private final TeamTokenService teamTokenService;
    private final ExecutorServiceScope executorServiceScope;
    private final String instanceOwner;

    public PolicyWorkspaceAccessService(
            TeamRepository teamRepository,
            WorkspaceRepository workspaceRepository,
            RbacService rbacService,
            TeamTokenService teamTokenService,
            ExecutorServiceScope executorServiceScope,
            @Value("${io.terrakube.owner}") String instanceOwner) {
        this.teamRepository = teamRepository;
        this.workspaceRepository = workspaceRepository;
        this.rbacService = rbacService;
        this.teamTokenService = teamTokenService;
        this.executorServiceScope = executorServiceScope;
        this.instanceOwner = instanceOwner;
    }

    @Transactional(readOnly = true)
    public boolean hasPolicyEvaluationPermission(Authentication authentication, String organizationId, String workspaceId) {
        if (authentication == null) {
            return false;
        }

        if (authentication instanceof JwtAuthenticationToken principalJwt) {
            String issuer = (String) principalJwt.getTokenAttributes().get("iss");
            if ("TerrakubeInternal".equals(issuer)) {
                InternalTokenType tokenType = InternalTokenClassifier.classify(principalJwt.getTokenAttributes());
                if (tokenType == InternalTokenType.WORKSPACE_EXECUTOR) {
                    Object tokenWsId = principalJwt.getTokenAttributes().get("workspaceId");
                    if (tokenWsId == null || !tokenWsId.toString().equalsIgnoreCase(workspaceId)) {
                        log.warn("Policy evaluation access denied: token workspaceId={} does not match requested workspaceId={}", tokenWsId, workspaceId);
                        return false;
                    }
                    Object tokenOrgId = principalJwt.getTokenAttributes().get("organizationId");
                    if (tokenOrgId != null && organizationId != null && !tokenOrgId.toString().equalsIgnoreCase(organizationId)) {
                        log.warn("Policy evaluation access denied: token organizationId={} does not match requested organizationId={}", tokenOrgId, organizationId);
                        return false;
                    }
                    return true;
                } else if (tokenType == InternalTokenType.EXECUTOR_SERVICE) {
                    // The executor daemon, for the workspace of the job its token names and no other
                    boolean covered = executorServiceScope != null
                            && executorServiceScope.coversWorkspaceInOrganization(principalJwt.getTokenAttributes(),
                                    organizationId, workspaceId);
                    if (!covered) {
                        log.warn("Policy evaluation access denied: executor service token for job {} does not cover workspace {}",
                                principalJwt.getTokenAttributes().get("jobId"), workspaceId);
                    }
                    return covered;
                }
                log.warn("Internal token cannot evaluate policy: {}", principalJwt.getTokenAttributes().get("sub"));
                return false;
            }

            List<String> groups = teamTokenService.getCurrentGroups(principalJwt);
            if (groups == null || groups.isEmpty()) {
                return false;
            }

            if (instanceOwner != null && groups.contains(instanceOwner)) {
                return true;
            }

            // Check organization-level teams
            try {
                UUID orgUuid = UUID.fromString(organizationId);
                List<Team> teams = teamRepository.findAllByOrganizationIdAndNameIn(orgUuid, groups);
                for (Team team : teams) {
                    if (rbacService.canManageWorkspace(team) || rbacService.canPlanJob(team)) {
                        return true;
                    }
                }
            } catch (IllegalArgumentException e) {
                log.warn("Invalid organizationId UUID: {}", organizationId);
                return false;
            }

            // Check workspace-level and project-level access
            try {
                UUID wsUuid = UUID.fromString(workspaceId);
                Optional<Workspace> workspaceOptional = workspaceRepository.findById(wsUuid);
                if (workspaceOptional.isPresent()) {
                    Workspace workspace = workspaceOptional.get();
                    if (workspace.getAccess() != null) {
                        for (Access access : workspace.getAccess()) {
                            if (groups.contains(access.getName()) &&
                                    (rbacService.canManageWorkspace(access) || rbacService.canPlanJob(access))) {
                                return true;
                            }
                        }
                    }

                    if (workspace.getProject() != null && workspace.getProject().getProjectAccess() != null) {
                        for (ProjectAccess pa : workspace.getProject().getProjectAccess()) {
                            if (groups.contains(pa.getName()) &&
                                    (rbacService.canManageWorkspace(pa) || rbacService.canPlanJob(pa))) {
                                return true;
                            }
                        }
                    }
                }
            } catch (IllegalArgumentException e) {
                log.warn("Invalid workspaceId UUID: {}", workspaceId);
                return false;
            }
        }

        return false;
    }
}
