package io.terrakube.registry.service.provider;

import feign.Headers;
import feign.RequestLine;

import java.util.List;
import java.util.Map;

/**
 * GraphQL client for the provider lookups of the registry protocol. It has response classes of its own
 * because those of the shared {@code TerrakubeClient} come from an external library and drop the fields
 * of hosted providers ({@code hosted}, {@code verified}, the ids, the signing key) without notice.
 *
 * <p>Elide returns every relationship, to-one included, as a connection of edges.
 */
public interface RegistryProviderClient {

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

    record Connection<T>(List<Edge<T>> edges, PageInfo pageInfo) {
    }

    record PageInfo(boolean hasNextPage, String endCursor, int totalRecords) {
    }

    record Edge<T>(T node) {
    }

    record Organization(String id, String name, Connection<Provider> provider) {
    }

    record Provider(String id, String name, boolean hosted, boolean imported, Connection<Version> version) {
    }

    record Version(
            String id,
            String versionNumber,
            String protocols,
            String status,
            boolean verified,
            Connection<SigningKey> signingKey,
            Connection<Implementation> implementation,
            Connection<Implementation> missingKey) {
    }

    record SigningKey(String id, String keyId, String asciiArmor) {
    }

    record Implementation(
            String id,
            String os,
            String arch,
            String filename,
            String downloadUrl,
            String shasumsUrl,
            String shasumsSignatureUrl,
            String shasum,
            String keyId,
            String asciiArmor,
            String trustSignature,
            String source,
            String sourceUrl,
            Long sizeBytes) {
    }
}
