package io.terrakube.api.rs.checks.workspace;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.Path;
import com.yahoo.elide.core.filter.expression.AndFilterExpression;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.filter.expression.OrFilterExpression;
import com.yahoo.elide.core.filter.predicates.FilterPredicate;
import com.yahoo.elide.core.filter.predicates.FalsePredicate;
import com.yahoo.elide.core.filter.predicates.InInsensitivePredicate;
import com.yahoo.elide.core.filter.predicates.InPredicate;
import com.yahoo.elide.core.filter.predicates.IsNullPredicate;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.FilterExpressionCheck;
import com.yahoo.elide.core.type.Type;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@SecurityCheck(WorkspaceReadFilter.RULE)
@AllArgsConstructor
public class WorkspaceReadFilter extends FilterExpressionCheck<Workspace> {

    public static final String RULE = "workspace read filter";

    private final GroupService groupService;
    private final RbacService rbacService;
    private final ExecutorServiceScope executorServiceScope;

    @Override
    public FilterExpression getFilterExpression(Type<?> entityClass, RequestScope requestScope) {
        if (requestScope.getUser() != null && requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt) {
            Map<String, Object> claims = jwt.getTokenAttributes();
            InternalTokenType tokenType = InternalTokenClassifier.classify(claims);
            if (tokenType == InternalTokenType.WORKSPACE_EXECUTOR) {
                try {
                    UUID wsId = UUID.fromString(claims.get("workspaceId").toString());
                    return new InPredicate(path(entityClass, requestScope, "id"), wsId);
                } catch (IllegalArgumentException e) {
                    return new FalsePredicate(path(entityClass, requestScope, "id"));
                }
            }
            // The executor daemon reads the workspace of the job its token names, and no other. It is decided
            // here, as a filter, and not by a check of its own next to this one in the read permission: any
            // check that needs the loaded row would stop Elide from paginating workspaces for everyone.
            if (tokenType == InternalTokenType.EXECUTOR_SERVICE) {
                return executorServiceScope.boundJob(claims)
                        .map(job -> job.getWorkspace())
                        .map(Workspace::getId)
                        .<FilterExpression>map(id -> new InPredicate(path(entityClass, requestScope, "id"), id))
                        .orElseGet(() -> new FalsePredicate(path(entityClass, requestScope, "id")));
            }
            // Every other internal token is in no team: this filter shows it nothing
            if (tokenType != InternalTokenType.NOT_INTERNAL) {
                return new FalsePredicate(path(entityClass, requestScope, "id"));
            }
        }

        Object[] groups = groupService.getEffectiveGroups(requestScope.getUser()).toArray();
        if (groups.length == 0) {
            return new FalsePredicate(path(entityClass, requestScope, "id"));
        }

        FilterExpression organizationAccess = new AndFilterExpression(
                new InPredicate(path(entityClass, requestScope, "organization.team.name"), groups),
                new OrFilterExpression(
                        new IsNullPredicate(path(entityClass, requestScope, "project.id")),
                        canManageWorkspace(entityClass, requestScope, "organization.team")));
        FilterExpression projectAccess =
                new InPredicate(path(entityClass, requestScope, "project.projectAccess.name"), groups);
        // Any workspace-level access grant (read, plan, write, admin, custom) can view the workspace.
        FilterExpression workspaceAccess = new InPredicate(path(entityClass, requestScope, "access.name"), groups);

        return new OrFilterExpression(organizationAccess, new OrFilterExpression(projectAccess, workspaceAccess));
    }

    @Override
    public boolean applyPredicateToObject(
            Workspace workspace, FilterPredicate predicate, RequestScope requestScope) {
        if (requestScope.getUser() != null && requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt) {
            Map<String, Object> claims = jwt.getTokenAttributes();
            InternalTokenType tokenType = InternalTokenClassifier.classify(claims);
            if (tokenType == InternalTokenType.WORKSPACE_EXECUTOR) {
                try {
                    UUID wsId = UUID.fromString(claims.get("workspaceId").toString());
                    return workspace.getId() != null && workspace.getId().equals(wsId);
                } catch (IllegalArgumentException e) {
                    return false;
                }
            }
            if (tokenType == InternalTokenType.EXECUTOR_SERVICE) {
                return executorServiceScope.coversWorkspace(claims, workspace);
            }
            if (tokenType != InternalTokenType.NOT_INTERNAL) {
                return false;
            }
        }

        // Single-resource checks cannot traverse relations hidden by Elide security.
        Set<String> groups = groupService.getEffectiveGroups(requestScope.getUser());
        if (groups.isEmpty()) {
            return false;
        }
        boolean organizationAccess = workspace.getOrganization() != null
                && workspace.getOrganization().getTeam() != null
                && workspace.getOrganization().getTeam().stream().anyMatch(team ->
                        groups.contains(team.getName())
                                && (workspace.getProject() == null || rbacService.canManageWorkspace(team)));
        boolean projectAccess = workspace.getProject() != null
                && workspace.getProject().getProjectAccess() != null
                && workspace.getProject().getProjectAccess().stream()
                        .anyMatch(access -> groups.contains(access.getName()));
        boolean workspaceAccess = workspace.getAccess() != null
                && workspace.getAccess().stream().anyMatch(access -> groups.contains(access.getName()));
        return organizationAccess || projectAccess || workspaceAccess;
    }

    private FilterExpression canManageWorkspace(Type<?> entityClass, RequestScope requestScope, String relation) {
        Path role = path(entityClass, requestScope, relation + ".role");
        FilterExpression customRole = new OrFilterExpression(
                new InInsensitivePredicate(role, "", "custom"),
                new IsNullPredicate(role));
        return new OrFilterExpression(
                new InInsensitivePredicate(role, "admin", "write"),
                new AndFilterExpression(
                        customRole,
                        // TruePredicate renders as "(1 = 1)" and ignores its path, so compare the column explicitly.
                        new InPredicate(path(entityClass, requestScope, relation + ".manageWorkspace"), true)));
    }

    private Path path(Type<?> entityClass, RequestScope requestScope, String field) {
        return new Path(entityClass, coreScope(requestScope).getDictionary(), field);
    }
}
