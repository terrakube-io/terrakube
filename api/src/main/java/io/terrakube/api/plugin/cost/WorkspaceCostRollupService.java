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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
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

        List<WorkspaceRepository.WorkspaceCostAggregate> rows = loadAggregates(
                organizationId, projectId, superUser, groups, hasOrgTeam, canManageAllWorkspacesInOrg);

        long totalVisibleWorkspaces = rows.stream().mapToLong(WorkspaceRepository.WorkspaceCostAggregate::getTotalCount).sum();
        if (project != null && !superUser && !canManageAllWorkspacesInOrg && totalVisibleWorkspaces == 0) {
            boolean directProjectMember = project.getProjectAccess() != null
                    && project.getProjectAccess().stream().anyMatch(pa -> groups.contains(pa.getName()));
            if (!directProjectMember) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
            }
        }

        return aggregate(organizationId, projectId, rows);
    }

    private List<WorkspaceRepository.WorkspaceCostAggregate> loadAggregates(
            UUID organizationId,
            UUID projectId,
            boolean superUser,
            Set<String> groups,
            boolean hasOrgTeam,
            boolean canManageAllWorkspacesInOrg) {
        if (superUser) {
            return projectId != null
                    ? workspaceRepository.aggregateProjectCostsForSuperUser(organizationId, projectId)
                    : workspaceRepository.aggregateOrganizationCostsForSuperUser(organizationId);
        }
        return projectId != null
                ? workspaceRepository.aggregateProjectCostsForGroups(
                        organizationId, projectId, groups, hasOrgTeam, canManageAllWorkspacesInOrg)
                : workspaceRepository.aggregateOrganizationCostsForGroups(
                        organizationId, groups, hasOrgTeam, canManageAllWorkspacesInOrg);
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
            List<WorkspaceRepository.WorkspaceCostAggregate> rows) {
        Map<String, CurrencyAccumulator> orgByCurrency = new HashMap<>();
        Map<String, ProjectAccumulator> byProject = new HashMap<>();
        int totalWorkspaces = 0;
        int pricedWorkspaces = 0;

        for (WorkspaceRepository.WorkspaceCostAggregate row : rows) {
            int rowTotal = Math.toIntExact(row.getTotalCount());
            int rowPriced = Math.toIntExact(row.getPricedCount());
            totalWorkspaces += rowTotal;
            if (rowPriced <= 0) {
                continue;
            }

            pricedWorkspaces += rowPriced;
            BigDecimal rowCost = row.getTotalCost() != null ? row.getTotalCost() : BigDecimal.ZERO;
            String currency = InfracostContextExtractor.sanitizeCurrency(row.getCostCurrency());
            orgByCurrency.computeIfAbsent(currency, k -> new CurrencyAccumulator()).add(rowCost, rowPriced);

            UUID rowProjId = row.getProjectId();
            String projKey = rowProjId != null ? rowProjId.toString() : UNASSIGNED_KEY;
            String projName = row.getProjectName() != null && !row.getProjectName().isBlank()
                    ? row.getProjectName()
                    : UNASSIGNED_NAME;
            ProjectAccumulator projAcc = byProject.computeIfAbsent(
                    projKey,
                    k -> new ProjectAccumulator(rowProjId != null ? rowProjId.toString() : null, projName));
            projAcc.add(currency, rowCost, rowPriced);
        }

        List<WorkspaceCostRollupResponse.CurrencyTotal> currencyTotals = toSortedCurrencyTotals(orgByCurrency);
        List<WorkspaceCostRollupResponse.ProjectTotal> projectTotals = byProject.values().stream()
                .map(ProjectAccumulator::toRecord)
                .sorted(Comparator
                        .comparingInt(WorkspaceCostRollupResponse.ProjectTotal::pricedCount).reversed()
                        .thenComparing(WorkspaceCostRollupResponse.ProjectTotal::projectName, String.CASE_INSENSITIVE_ORDER))
                .toList();

        return new WorkspaceCostRollupResponse(
                organizationId.toString(),
                projectId != null ? projectId.toString() : null,
                totalWorkspaces,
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

        void add(BigDecimal amount, int pricedCount) {
            total = total.add(amount);
            count += pricedCount;
        }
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

        void add(String currency, BigDecimal cost, int count) {
            pricedCount += count;
            byCurrency.computeIfAbsent(currency, k -> new CurrencyAccumulator()).add(cost, count);
        }

        WorkspaceCostRollupResponse.ProjectTotal toRecord() {
            return new WorkspaceCostRollupResponse.ProjectTotal(
                    projectId,
                    projectName,
                    pricedCount,
                    toSortedCurrencyTotals(byCurrency)
            );
        }
    }
}
