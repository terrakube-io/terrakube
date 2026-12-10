package io.terrakube.api.plugin.cost;

import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceCostRollupService {

    private static final String UNASSIGNED_KEY = "__unassigned__";
    private static final String UNASSIGNED_NAME = "Unassigned";

    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final WorkspaceRepository workspaceRepository;
    private final TeamRepository teamRepository;
    private final AuthenticatedUser authenticatedUser;
    private final GroupService groupService;
    private final RbacService rbacService;

    @Transactional(readOnly = true)
    public WorkspaceCostRollupResponse getCostSummary(
            String organizationIdRaw,
            String projectIdRaw,
            Authentication authentication) {
        if (authentication == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }
        if (authentication instanceof JwtAuthenticationToken jwt) {
            InternalTokenType tokenType = InternalTokenClassifier.classify(jwt.getTokenAttributes());
            if (tokenType != InternalTokenType.NOT_INTERNAL) {
                log.warn("Rejected internal token {} for organization cost summary", tokenType);
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Internal tokens cannot access cost summaries");
            }
        }

        UUID organizationId = parseUuid(organizationIdRaw, "organizationId");
        UUID projectId = (projectIdRaw != null && !projectIdRaw.isBlank())
                ? parseUuid(projectIdRaw.trim(), "projectId")
                : null;

        Organization organization = organizationRepository.findById(organizationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization not found"));

        Project project = null;
        if (projectId != null) {
            project = projectRepository.findById(projectId)
                    .filter(p -> p.getOrganization() != null && organizationId.equals(p.getOrganization().getId()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found"));
        }

        User elideUser = new User(authentication);
        boolean superUser = authenticatedUser.isSuperUser(elideUser);
        Set<String> groups = superUser ? Set.of() : safeGroups(elideUser);

        boolean hasOrgTeam = false;
        boolean canManageAllWorkspacesInOrg = false;
        if (!superUser) {
            if (groups.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
            }
            List<Team> matchingTeams = teamRepository.findAllByOrganizationIdAndNameIn(
                    organizationId, List.copyOf(groups));
            hasOrgTeam = !matchingTeams.isEmpty();
            canManageAllWorkspacesInOrg = matchingTeams.stream().anyMatch(rbacService::canManageWorkspace);

            boolean hasProjectAccess = groupService.isMemberWithProjectAccess(elideUser, organization);
            boolean hasWorkspaceAccess = groupService.isMemberWithLimitedAccessV2(elideUser, organization);
            if (!hasOrgTeam && !hasProjectAccess && !hasWorkspaceAccess) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
            }
        }

        List<Workspace> candidateWorkspaces = loadCandidateWorkspaces(organization, project);
        List<Workspace> visibleWorkspaces = new ArrayList<>();
        for (Workspace workspace : candidateWorkspaces) {
            if (workspace == null || workspace.isDeleted()) {
                continue;
            }
            if (isWorkspaceVisible(workspace, superUser, groups, hasOrgTeam, canManageAllWorkspacesInOrg)) {
                visibleWorkspaces.add(workspace);
            }
        }

        if (project != null && !superUser && !canManageAllWorkspacesInOrg && visibleWorkspaces.isEmpty()) {
            boolean directProjectMember = project.getProjectAccess() != null
                    && project.getProjectAccess().stream().anyMatch(pa -> groups.contains(pa.getName()));
            if (!directProjectMember) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
            }
        }

        return aggregate(organizationId, projectId, visibleWorkspaces);
    }

    private List<Workspace> loadCandidateWorkspaces(Organization organization, Project project) {
        if (project != null) {
            return workspaceRepository.findAllByProject_Id(project.getId()).stream()
                    .filter(w -> w.getOrganization() != null && organization.getId().equals(w.getOrganization().getId()))
                    .toList();
        }
        return workspaceRepository.findAllByOrganization(organization);
    }

    private static boolean isWorkspaceVisible(
            Workspace workspace,
            boolean superUser,
            Set<String> groups,
            boolean hasOrgTeam,
            boolean canManageAllWorkspacesInOrg) {
        if (superUser) {
            return true;
        }
        boolean orgAccess = hasOrgTeam && (workspace.getProject() == null || canManageAllWorkspacesInOrg);
        boolean projectAccess = workspace.getProject() != null
                && workspace.getProject().getProjectAccess() != null
                && workspace.getProject().getProjectAccess().stream()
                        .anyMatch(pa -> groups.contains(pa.getName()));
        boolean workspaceAccess = workspace.getAccess() != null
                && workspace.getAccess().stream().anyMatch(a -> groups.contains(a.getName()));
        return orgAccess || projectAccess || workspaceAccess;
    }

    private Set<String> safeGroups(User elideUser) {
        Set<String> resolved = groupService.getEffectiveGroups(elideUser);
        return resolved != null ? resolved : Set.of();
    }

    private static UUID parseUuid(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing " + fieldName);
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid " + fieldName + " UUID");
        }
    }

    private static WorkspaceCostRollupResponse aggregate(
            UUID organizationId,
            UUID projectId,
            List<Workspace> workspaces) {
        Map<String, CurrencyAccumulator> orgByCurrency = new HashMap<>();
        Map<String, ProjectAccumulator> byProject = new HashMap<>();
        int pricedWorkspaces = 0;

        for (Workspace workspace : workspaces) {
            BigDecimal cost = workspace.getCurrentMonthlyCost();
            if (cost == null) {
                continue;
            }
            pricedWorkspaces++;
            String currency = InfracostContextExtractor.sanitizeCurrency(workspace.getCostCurrency());
            orgByCurrency.computeIfAbsent(currency, k -> new CurrencyAccumulator()).add(cost);

            Project proj = workspace.getProject();
            String projKey = proj != null && proj.getId() != null ? proj.getId().toString() : UNASSIGNED_KEY;
            String projName = proj != null && proj.getName() != null && !proj.getName().isBlank()
                    ? proj.getName()
                    : UNASSIGNED_NAME;
            ProjectAccumulator projAcc = byProject.computeIfAbsent(
                    projKey,
                    k -> new ProjectAccumulator(proj != null && proj.getId() != null ? proj.getId().toString() : null, projName));
            projAcc.add(currency, cost);
        }

        List<WorkspaceCostRollupResponse.CurrencyTotal> currencyTotals = toSortedCurrencyTotals(orgByCurrency);
        List<WorkspaceCostRollupResponse.ProjectTotal> projectTotals = byProject.values().stream()
                .map(ProjectAccumulator::toRecord)
                .sorted(Comparator
                        .comparing(ProjectTotalWithSort::totalMonthlyMax, Comparator.reverseOrder())
                        .thenComparing(p -> p.record().projectName(), String.CASE_INSENSITIVE_ORDER))
                .map(ProjectTotalWithSort::record)
                .toList();

        return new WorkspaceCostRollupResponse(
                organizationId.toString(),
                projectId != null ? projectId.toString() : null,
                workspaces.size(),
                pricedWorkspaces,
                true,
                currencyTotals,
                projectTotals
        );
    }

    private static List<WorkspaceCostRollupResponse.CurrencyTotal> toSortedCurrencyTotals(
            Map<String, CurrencyAccumulator> map) {
        return map.entrySet().stream()
                .map(e -> new WorkspaceCostRollupResponse.CurrencyTotal(
                        e.getKey(),
                        e.getValue().total,
                        e.getValue().count))
                .sorted(Comparator
                        .comparing(WorkspaceCostRollupResponse.CurrencyTotal::totalMonthlyCost, Comparator.reverseOrder())
                        .thenComparing(WorkspaceCostRollupResponse.CurrencyTotal::currency))
                .toList();
    }

    private static final class CurrencyAccumulator {
        private BigDecimal total = BigDecimal.ZERO;
        private int count = 0;

        void add(BigDecimal amount) {
            total = total.add(amount);
            count++;
        }
    }

    private record ProjectTotalWithSort(
            WorkspaceCostRollupResponse.ProjectTotal record,
            BigDecimal totalMonthlyMax) {
    }

    private static final class ProjectAccumulator {
        private final String projectId;
        private final String projectName;
        private int pricedCount = 0;
        private final Map<String, CurrencyAccumulator> byCurrency = new HashMap<>();

        ProjectAccumulator(String projectId, String projectName) {
            this.projectId = projectId;
            this.projectName = projectName;
        }

        void add(String currency, BigDecimal cost) {
            pricedCount++;
            byCurrency.computeIfAbsent(currency, k -> new CurrencyAccumulator()).add(cost);
        }

        ProjectTotalWithSort toRecord() {
            List<WorkspaceCostRollupResponse.CurrencyTotal> totals = toSortedCurrencyTotals(byCurrency);
            BigDecimal maxAmount = totals.stream()
                    .map(WorkspaceCostRollupResponse.CurrencyTotal::totalMonthlyCost)
                    .max(Comparator.naturalOrder())
                    .orElse(BigDecimal.ZERO);
            return new ProjectTotalWithSort(
                    new WorkspaceCostRollupResponse.ProjectTotal(projectId, projectName, pricedCount, totals),
                    maxAmount
            );
        }
    }
}
