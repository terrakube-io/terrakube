package io.terrakube.registry.service.module;

import feign.Headers;
import feign.RequestLine;
import io.terrakube.registry.service.search.RegistryPathValidator;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The external Terrakube client has no module grant fields. Keep these reads on Elide. */
public interface RegistryModuleCatalogClient {

    @RequestLine("POST /graphql/api/v1")
    @Headers("Content-Type: application/json")
    Result search(Query request);

    record Address(String organization, String module, String provider) {
        boolean valid() {
            return RegistryPathValidator.isValidIdentifiers(organization, module, provider);
        }
    }

    record Query(String query, Map<String, String> variables) {}
    record Result(Data data, List<?> errors) {}
    record Data(Connection<Publisher> organization) {}
    record Connection<T>(List<Edge<T>> edges) {}
    record Edge<T>(T node) {}
    record Publisher(UUID id, String name, Connection<PublishedModule> module) {}
    record PublishedModule(UUID id, String name, String provider, String tagPrefix, String folder,
            Connection<Grant> share,
            Connection<Release> version) {}
    record Grant(UUID id, UUID consumerId) {}
    record Release(UUID id, String version, String status, String gitTag, String commit,
            String previewBranch, String previewSha256) {}
}
