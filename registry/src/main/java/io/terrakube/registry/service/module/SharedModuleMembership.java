package io.terrakube.registry.service.module;

import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Edge;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Grant;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Group;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.MemberWorkspace;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.MembershipData;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * One module request. Only the SDK can confirm access. Narrow its candidates using the named,
 * enabled consumers of this module, without retaining a decision across requests.
 */
final class SharedModuleMembership {
    private static final String TEAMS = """
            query ($orgs: String, $names: String, $start: StringOrInt!) {
              organization(filter: $orgs, first: 500, after: 0, sort: "id") { edges { node {
                id disabled
                team(filter: $names, first: 500, after: $start, sort: "id") {
                  pageInfo { totalRecords }
                  edges { node { id name } }
                }
              } } }
            }
            """;
    private static final String WORKSPACES = """
            query ($orgs: String, $names: String, $after: StringOrInt!, $start: StringOrInt!) {
              workspace(filter: $orgs, first: 500, after: $after, sort: "id") {
                pageInfo { totalRecords }
                edges { node {
                  id organization { edges { node { id disabled } } }
                  access(filter: $names, first: 500, after: $start, sort: "id") {
                    pageInfo { totalRecords }
                    edges { node { id name } }
                  }
                } }
              }
            }
            """;
    private static final Pattern SIMPLE_GROUP = Pattern.compile("[-a-zA-Z0-9._:/@ +]{1,128}");
    // Allow a first match and eight alternatives if a candidate has just lost membership.
    // Share the directory budget across grant, workspace and nested permission pages.
    private static final int MAX_CONFIRMATIONS = 9;
    private static final int MAX_QUERIES = 2 * ModuleVersions.MAX_ROWS / ModuleVersions.PAGE_SIZE;

    @FunctionalInterface
    interface Verifier {
        boolean authorized(Grant grant, UnaryOperator<Response<List<Team>>> completeTeams);
    }

    private final RegistryModuleCatalogClient client;
    private final Set<String> groups;
    private final Verifier live;
    private final Set<UUID> checked = new HashSet<>();
    private int queries;

    SharedModuleMembership(RegistryModuleCatalogClient client, Set<String> groups, Verifier live) {
        this.client = client;
        this.groups = groups;
        this.live = live;
    }

    Optional<Grant> find(List<Grant> grants) {
        if (grants.size() <= 2) {
            return grants.stream().filter(this::confirm).findFirst();
        }
        // Preserve the SDK's instance-owner check and cheap first match.
        if (checked.isEmpty()) {
            if (confirm(grants.getFirst())) {
                return Optional.of(grants.getFirst());
            }
            grants = grants.subList(1, grants.size());
        }
        if (groups == null || groups.isEmpty()) {
            return Optional.empty();
        }
        var requested = grants.stream().collect(Collectors.toMap(Grant::consumerId, Function.identity()));
        var enabled = new HashMap<UUID, Grant>();
        String names = nameFilter(groups);
        var team = scan((scope, start) -> {
            String filter = ids(scope.isEmpty() ? requested.keySet() : scope) + ";disabled==false";
            var response = query(TEAMS, Map.of("orgs", filter, "names", names, "start", start));
            var rows = new ArrayList<Membership>();
            for (var edge : edges(response.organization())) {
                var consumer = edge.node();
                var grant = requested.get(consumer.id());
                if (grant != null && Boolean.FALSE.equals(consumer.disabled())) {
                    enabled.put(consumer.id(), grant);
                    rows.add(new Membership(consumer.id(), grant, consumer.team()));
                }
            }
            return rows;
        }, this::confirm);
        if (team.isPresent()) {
            return team;
        }
        enabled.keySet().removeAll(checked);
        return enabled.isEmpty() ? Optional.empty() : workspaceMember(enabled, names);
    }

    private Optional<Grant> workspaceMember(Map<UUID, Grant> enabled, String names) {
        // Page workspaces across consumers. A workspace can itself have multiple pages of access.
        String filter = "organization." + ids(enabled.keySet());
        var pages = new ModuleVersions.Pages();
        var seen = new HashSet<UUID>();
        boolean more;
        do {
            var page = workspaces(filter, names, pages.offset(), "0");
            more = pages.advance(page);
            var match = scan((scope, start) -> {
                var result = scope.isEmpty() ? page : workspaces(filter + ";" + ids(scope), names, 0, start);
                var rows = new ArrayList<Membership>();
                for (var edge : edges(result)) {
                    var workspace = edge.node();
                    if (workspace.id() == null || (scope.isEmpty() && !seen.add(workspace.id()))) {
                        throw ModuleVersions.incomplete();
                    }
                    var owners = edges(workspace.organization());
                    if (owners.size() != 1) {
                        throw ModuleVersions.incomplete();
                    }
                    var owner = owners.getFirst().node();
                    var grant = enabled.get(owner.id());
                    if (grant != null && Boolean.FALSE.equals(owner.disabled())) {
                        rows.add(new Membership(workspace.id(), grant, workspace.access()));
                    }
                }
                return rows;
            }, (grant, access) -> confirm(grant));
            if (match.isPresent()) {
                return match;
            }
        } while (more);
        return Optional.empty();
    }

    private Connection<MemberWorkspace> workspaces(String filter, String names, int after, String start) {
        var result = query(WORKSPACES, Map.of("orgs", filter, "names", names, "after", Integer.toString(after),
                "start", start)).workspace();
        if (result == null || result.pageInfo() == null) {
            throw ModuleVersions.incomplete();
        }
        return result;
    }

    private record Membership(UUID parent, Grant grant, Connection<Group> entries) {}
    private record Cursor(Grant grant, int total, ModuleVersions.Pages pages, Set<UUID> seen) {
        Cursor(Grant grant, int total) {
            this(grant, total, new ModuleVersions.Pages(), new HashSet<>());
        }
    }

    // Continue only the parents with more rows. A full nested list cannot exclude the caller.
    private Optional<Grant> scan(BiFunction<Set<UUID>, String, List<Membership>> load,
                                 BiPredicate<Grant, Group> verify) {
        Map<UUID, Cursor> pending = Map.of();
        int offset = 0;
        while (true) {
            var rows = load.apply(pending.keySet(), Integer.toString(offset));
            if (!pending.isEmpty() && pending.size() != rows.size()) {
                throw ModuleVersions.incomplete();
            }
            var next = new HashMap<UUID, Cursor>();
            var parents = new HashSet<UUID>();
            for (var row : rows) {
                if (!parents.add(row.parent()) || row.entries() == null || row.entries().pageInfo() == null) {
                    throw ModuleVersions.incomplete();
                }
                int total = row.entries().pageInfo().totalRecords();
                var cursor = pending.isEmpty() ? new Cursor(row.grant(), total) : pending.get(row.parent());
                if (cursor == null || !cursor.grant().equals(row.grant()) || cursor.total() != total) {
                    throw ModuleVersions.incomplete();
                }
                boolean more = cursor.pages().advance(row.entries());
                var match = matchingGroup(row.entries(), cursor.seen());
                if (match != null && verify.test(row.grant(), match)) {
                    return Optional.of(row.grant());
                }
                if (more && !checked.contains(row.grant().consumerId())) {
                    next.put(row.parent(), cursor);
                }
            }
            if (next.isEmpty()) {
                return Optional.empty();
            }
            // With several parents Elide sorts the relationship in memory. With one it
            // sorts in SQL, where UUIDs can order differently. Never mix those offsets.
            if (rows.size() > 1 && next.size() == 1) {
                next.replaceAll((id, cursor) -> new Cursor(cursor.grant(), cursor.total()));
                offset = 0;
            } else {
                offset += ModuleVersions.PAGE_SIZE;
            }
            pending = next;
        }
    }

    private Group matchingGroup(Connection<Group> entries, Set<UUID> seen) {
        Group match = null;
        for (var edge : edges(entries)) {
            var group = edge.node();
            if (group.id() == null || !seen.add(group.id())) {
                throw ModuleVersions.incomplete();
            }
            if (group.name() != null && !group.name().isBlank() && groups.contains(group.name())) {
                match = group;
            }
        }
        return match;
    }

    private boolean confirm(Grant grant) {
        return confirm(grant, null);
    }

    private boolean confirm(Grant grant, Group candidate) {
        if (!checked.add(grant.consumerId())) {
            return false;
        }
        if (checked.size() > MAX_CONFIRMATIONS) {
            throw ModuleVersions.incomplete();
        }
        return live.authorized(grant, page -> completeTeams(grant.consumerId(), candidate, page));
    }

    // The SDK reads one unpaged JSON:API response. A full page cannot rule out a team.
    // Discover an exact candidate using scoped POSTs and let the SDK decide on the live row.
    private Response<List<Team>> completeTeams(UUID org, Group candidate, Response<List<Team>> first) {
        if (first == null || first.getData() == null) {
            throw ModuleVersions.incomplete();
        }
        if (groups == null || groups.isEmpty() || first.getData().size() < ModuleVersions.PAGE_SIZE) {
            return first;
        }
        for (Team team : first.getData()) {
            if (team == null || team.getAttributes() == null || team.getAttributes().getName() == null) {
                throw ModuleVersions.incomplete();
            }
            if (groups.contains(team.getAttributes().getName())) {
                return first;
            }
        }
        if (candidate != null) {
            return liveTeam(org, candidate);
        }
        // The first grant and small grant lists have not gone through the batched team scan.
        var pages = new ModuleVersions.Pages();
        var seen = new HashSet<UUID>();
        String names = nameFilter(groups);
        boolean more;
        do {
            var result = query(TEAMS, Map.of("orgs", "id==" + org + ";disabled==false",
                    "names", names, "start", Integer.toString(pages.offset())));
            var owners = edges(result.organization());
            if (owners.size() != 1 || !org.equals(owners.getFirst().node().id())
                    || !Boolean.FALSE.equals(owners.getFirst().node().disabled())) {
                throw ModuleVersions.incomplete();
            }
            var teams = owners.getFirst().node().team();
            if (teams == null || teams.pageInfo() == null) {
                throw ModuleVersions.incomplete();
            }
            more = pages.advance(teams);
            Group match = matchingGroup(teams, seen);
            if (match != null) {
                return liveTeam(org, match);
            }
        } while (more);
        return first;
    }

    private Response<List<Team>> liveTeam(UUID org, Group match) {
        Response<List<Team>> result = client.team(org, match.id());
        if (result == null || result.getData() == null || result.getData().size() != 1) {
            throw ModuleVersions.incomplete();
        }
        Team team = result.getData().getFirst();
        var owner = Optional.ofNullable(team).map(Team::getRelationships)
                .map(r -> r.getOrganization()).map(o -> o.getData()).orElseThrow(ModuleVersions::incomplete);
        if (!"organization".equals(owner.getType()) || !org.toString().equals(owner.getId())
                || !"team".equals(team.getType()) || !match.id().toString().equals(team.getId())
                || team.getAttributes() == null || !match.name().equals(team.getAttributes().getName())) {
            throw ModuleVersions.incomplete();
        }
        return result;
    }

    private static String ids(Set<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "id=in=(", ")"));
    }

    private static String nameFilter(Set<String> groups) {
        // Never splice arbitrary identity-provider claims into a filter. For unusual or large
        // group lists, read the scoped names and use the same exact comparison in memory.
        if (groups.size() > 100 || groups.stream().anyMatch(g -> g == null || !SIMPLE_GROUP.matcher(g).matches())) {
            return "id=isnull=false";
        }
        return "name=in=('" + String.join("','", groups) + "')";
    }

    private static <T> List<Edge<T>> edges(Connection<T> connection) {
        if (connection == null || connection.edges() == null || connection.edges().size() > ModuleVersions.PAGE_SIZE) {
            throw ModuleVersions.incomplete();
        }
        return connection.edges();
    }

    private MembershipData query(String query, Map<String, String> variables) {
        if (++queries > MAX_QUERIES) {
            throw ModuleVersions.incomplete();
        }
        var response = client.memberships(new Query(query, variables));
        if (response == null || response.data() == null || (response.errors() != null && !response.errors().isEmpty())) {
            throw ModuleVersions.incomplete();
        }
        return response.data();
    }
}
