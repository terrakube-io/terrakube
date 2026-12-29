package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read a complete publisher listing, including previews. Only cache the result after the last page. */
final class ModuleVersions {
    static final int PAGE_SIZE = 500;
    static final int MAX_ROWS = 100_000;

    private static final String SEARCH = """
            query ($organizationFilter: String, $moduleFilter: String, $after: StringOrInt!) {
              organization(filter: $organizationFilter) { edges { node {
                id name
                module(filter: $moduleFilter) { edges { node {
                  id name provider
                  version(filter: "status!=removed", sort: "id", first: 500, after: $after) {
                    pageInfo { totalRecords }
                    edges { node { id version } }
                  }
                } } }
              } } }
            }
            """;

    private static final String TAG = """
            query ($organizationFilter: String, $moduleFilter: String, $versionFilter: String) {
              organization(filter: $organizationFilter) { edges { node {
                id module(filter: $moduleFilter) { edges { node {
                  id version(filter: $versionFilter) { edges { node { id version gitTag } } }
                } } }
              } } }
            }
            """;

    private ModuleVersions() {}

    private record Identity(UUID owner, UUID module) {}

    // Elide's cursor is an offset. An earlier removal can skip a row on the next page.
    // Check the original total before accepting any page, including a short final one.
    static final class Pages {
        private int offset;
        private int total;

        int offset() {
            return offset;
        }

        boolean advance(Connection<?> page) {
            if (page == null || page.edges() == null) {
                throw incomplete();
            }
            int size = page.edges().size();
            if (page.pageInfo() == null) {
                if (offset == 0 && size < PAGE_SIZE) {
                    return false;
                }
                throw incomplete();
            }
            int count = page.pageInfo().totalRecords();
            int end = offset + size;
            if (size > PAGE_SIZE || end > MAX_ROWS || end > count || (offset > 0 && count != total)
                    || (size < PAGE_SIZE && end != count)) {
                throw incomplete();
            }
            total = count;
            offset = end;
            return offset < total;
        }
    }

    static List<String> list(RegistryModuleCatalogClient api, String organization, String module, String provider) {
        var versions = new LinkedHashSet<String>();
        var ids = new HashSet<UUID>();
        var pages = new Pages();
        Identity expected = null;
        while (true) {
            var request = new Query(SEARCH, Map.of(
                    "organizationFilter", "name==" + organization,
                    "moduleFilter", "name==" + module + ";provider==" + provider,
                    "after", Integer.toString(pages.offset())));
            var result = api.search(request);
            if (result == null || result.data() == null || (result.errors() != null && !result.errors().isEmpty())) {
                throw incomplete();
            }
            var owners = result.data().organization().edges().stream()
                    .filter(edge -> organization.equals(edge.node().name())).toList();
            if (owners.isEmpty() && expected == null) {
                return List.of();
            }
            if (owners.size() != 1) {
                throw incomplete();
            }
            var owner = owners.getFirst().node();
            var modules = owner.module().edges().stream()
                    .filter(edge -> module.equals(edge.node().name()) && provider.equals(edge.node().provider()))
                    .toList();
            if (modules.isEmpty() && expected == null) {
                return List.of();
            }
            if (modules.size() != 1) {
                throw incomplete();
            }
            var selected = modules.getFirst().node();
            var row = new Identity(owner.id(), selected.id());
            if (expected != null && !expected.equals(row)) {
                throw incomplete();
            }
            boolean more = pages.advance(selected.version());
            for (var edge : selected.version().edges()) {
                var release = edge.node();
                if (release.version() == null || !versions.add(release.version()) || !ids.add(release.id())) {
                    throw incomplete();
                }
            }
            if (!more) {
                return List.copyOf(versions);
            }
            if (row.owner() == null || row.module() == null || ids.contains(null)) {
                throw incomplete();
            }
            expected = row;
        }
    }

    /** Old releases may have no gitTag. Look up the requested version even when it is beyond page one. */
    static String gitTag(TerrakubeClient api, String organizationId, String moduleId, String version) {
        var request = new GraphQLRequest(TAG, Map.of(
                "organizationFilter", "id==" + organizationId,
                "moduleFilter", "id==" + moduleId,
                "versionFilter", "version==" + version));
        var result = api.searchOrganizationModules(request);
        if (result == null) {
            return null;
        }
        if (result.getData() == null || (result.getErrors() != null && !result.getErrors().isEmpty())) {
            throw incomplete();
        }
        var owners = result.getData().getOrganization().getEdges();
        if (owners.size() != 1 || !organizationId.equals(owners.getFirst().getNode().getId())) {
            throw incomplete();
        }
        var modules = owners.getFirst().getNode().getModule().getEdges();
        if (modules.size() != 1 || !moduleId.equals(modules.getFirst().getNode().getId())) {
            throw incomplete();
        }
        var versions = modules.getFirst().getNode().getVersion().getEdges();
        if (versions.isEmpty()) {
            return null;
        }
        if (versions.size() != 1 || !version.equals(versions.getFirst().getNode().getVersion())) {
            throw incomplete();
        }
        return versions.getFirst().getNode().getGitTag();
    }

    static StorageUnavailableException incomplete() {
        return new StorageUnavailableException("Incomplete module catalogue", null);
    }
}
