package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.queries.search.module.VersionEdge;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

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

    private record Identity(String owner, String module) {}

    static List<String> list(TerrakubeClient api, String organization, String module, String provider) {
        var versions = new LinkedHashSet<String>();
        var ids = new HashSet<String>();
        Identity expected = null;
        while (true) {
            var request = new GraphQLRequest(SEARCH, Map.of(
                    "organizationFilter", "name==" + organization,
                    "moduleFilter", "name==" + module + ";provider==" + provider,
                    "after", Integer.toString(versions.size())));
            var result = api.searchOrganizationModules(request);
            if (result == null || result.getData() == null || (result.getErrors() != null && !result.getErrors().isEmpty())) {
                throw incomplete();
            }
            var owners = result.getData().getOrganization().getEdges().stream()
                    .filter(edge -> organization.equals(edge.getNode().getName())).toList();
            if (owners.isEmpty() && expected == null) {
                return List.of();
            }
            if (owners.size() != 1) {
                throw incomplete();
            }
            var owner = owners.getFirst().getNode();
            var modules = owner.getModule().getEdges().stream()
                    .filter(edge -> module.equals(edge.getNode().getName()) && provider.equals(edge.getNode().getProvider()))
                    .toList();
            if (modules.isEmpty() && expected == null) {
                return List.of();
            }
            if (modules.size() != 1) {
                throw incomplete();
            }
            var selected = modules.getFirst().getNode();
            var row = new Identity(owner.getId(), selected.getId());
            var page = selected.getVersion().getEdges();
            if (expected != null && !expected.equals(row) || page.size() > PAGE_SIZE
                    || versions.size() + page.size() > MAX_ROWS) {
                throw incomplete();
            }
            for (VersionEdge edge : page) {
                var release = edge.getNode();
                if (release.getVersion() == null || !versions.add(release.getVersion()) || !ids.add(release.getId())) {
                    throw incomplete();
                }
            }
            // The client exposes edges only. An exact multiple needs one final empty page.
            if (page.size() < PAGE_SIZE) {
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
