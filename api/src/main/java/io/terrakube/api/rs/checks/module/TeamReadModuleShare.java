package io.terrakube.api.rs.checks.module;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.Path;
import com.yahoo.elide.core.filter.expression.AndFilterExpression;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.filter.predicates.FalsePredicate;
import com.yahoo.elide.core.filter.predicates.FilterPredicate;
import com.yahoo.elide.core.filter.predicates.InPredicate;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.FilterExpressionCheck;
import com.yahoo.elide.core.type.Type;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.request.RequestScopedMemo;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.rs.module.ModuleShare;
import io.terrakube.api.rs.team.Team;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** A row-only read check prevents Elide from paginating grants, including registry queries. */
@SecurityCheck(TeamReadModuleShare.RULE)
@RequiredArgsConstructor
public class TeamReadModuleShare extends FilterExpressionCheck<ModuleShare> {
    public static final String RULE = "team read module share";

    private final GroupService groupService;
    private final TeamManageModuleShare manager;
    private final TeamRepository teams;
    private final RbacService rbac;

    // Keep the same team and role requirements as RbacService.canManageModule.
    @Override
    public FilterExpression getFilterExpression(Type<?> type, RequestScope scope) {
        var dictionary = coreScope(scope).getDictionary();
        var user = scope.getUser();
        if (!manager.interactive(user)) {
            return new FalsePredicate(new Path(type, dictionary, "id"));
        }
        Set<String> groups = groupService.getEffectiveGroups(user);
        // Use the same role normalisation as writes. Match the group and permission on the
        // same team and filter by owner, so two qualifying teams cannot duplicate grant rows.
        var candidates = RequestScopedMemo.memoize(TeamReadModuleShare.class.getName(), List.of(groups),
                () -> teamsFor(groups));
        Object[] owners = candidates.stream()
                .filter(team -> groups.contains(team.getName()) && rbac.canManageModule(team))
                .map(team -> team.getOrganization().getId()).distinct().toArray();
        if (owners.length == 0) {
            return new FalsePredicate(new Path(type, dictionary, "id"));
        }
        return new AndFilterExpression(
                new InPredicate(new Path(type, dictionary, "module.organization.disabled"), false),
                new InPredicate(new Path(type, dictionary, "module.organization.id"), owners));
    }

    private List<Team> teamsFor(Set<String> groups) {
        var names = List.copyOf(groups);
        var matches = new ArrayList<Team>();
        for (int start = 0; start < names.size(); start += 500) {
            matches.addAll(teams.findAllByNameInAndOrganizationDisabledFalse(
                    names.subList(start, Math.min(names.size(), start + 500))));
        }
        return matches;
    }

    @Override
    public boolean applyPredicateToObject(ModuleShare entity, FilterPredicate predicate, RequestScope scope) {
        return manager.ok(entity, scope, Optional.empty());
    }
}
