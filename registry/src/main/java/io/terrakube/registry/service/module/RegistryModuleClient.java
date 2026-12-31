package io.terrakube.registry.service.module;

import feign.Headers;
import feign.RequestLine;

import java.util.List;
import java.util.Map;

/**
 * GraphQL client for one module version. The response classes of the shared {@code TerrakubeClient} come from an
 * external library and drop the module's folder and the version's status without notice.
 */
public interface RegistryModuleClient {

    @RequestLine("POST /graphql/api/v1")
    @Headers("Content-Type: application/json")
    SearchResponse search(Query query);

    /** Path values go in {@code variables}, never into {@code query}. */
    record Query(String query, Map<String, String> variables) {
    }

    record SearchResponse(SearchData data) {
    }

    record SearchData(Connection<Organization> organization) {
    }

    record Connection<T>(List<Edge<T>> edges) {
    }

    record Edge<T>(T node) {
    }

    record Organization(String name, Connection<Module> module) {
    }

    record Module(String name, String provider, String folder, Connection<Version> version) {
    }

    record Version(String id, String version, String commit, String gitTag, String status, String legacyArchiveKey) {
    }
}
