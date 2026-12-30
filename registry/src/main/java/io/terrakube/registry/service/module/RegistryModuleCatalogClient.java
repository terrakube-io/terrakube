package io.terrakube.registry.service.module;

import feign.Headers;
import feign.Param;
import feign.RequestLine;
import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.service.search.RegistryPathValidator;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The external Terrakube client omits module grants and version page totals. Keep these reads on Elide. */
public interface RegistryModuleCatalogClient {

    @RequestLine("POST /graphql/api/v1")
    @Headers("Content-Type: application/json")
    Result search(Query request);

    @RequestLine("POST /graphql/api/v1")
    @Headers("Content-Type: application/json")
    MembershipResult memberships(Query request);

    @RequestLine("GET /api/v1/organization/{org}/team?filter[team]=id=={team}")
    Response<List<Team>> team(@Param("org") UUID organizationId, @Param("team") UUID teamId);

    record Address(String organization, String module, String provider) {
        boolean valid() {
            return RegistryPathValidator.isValidIdentifiers(organization, module, provider);
        }
    }

    record Query(String query, Map<String, String> variables) {}
    record Result(Data data, List<?> errors) {}
    record Data(Connection<Publisher> organization) {}
    record PageInfo(int totalRecords) {}
    record Connection<T>(List<Edge<T>> edges, PageInfo pageInfo) {
        public Connection(List<Edge<T>> edges) {
            this(edges, null);
        }
    }
    record Edge<T>(T node) {}
    record Publisher(UUID id, String name, Connection<PublishedModule> module) {}
    record PublishedModule(UUID id, String name, String provider, String tagPrefix, String folder,
            Connection<Grant> share,
            Connection<Release> version) {}
    record Grant(UUID id, UUID consumerId) {}
    record MembershipResult(MembershipData data, List<?> errors) {}
    record MembershipData(Connection<Consumer> organization, Connection<MemberWorkspace> workspace) {}
    record Consumer(UUID id, Boolean disabled, Connection<Group> team) {}
    record MemberWorkspace(UUID id, Connection<Consumer> organization, Connection<Group> access) {}
    record Group(UUID id, String name) {}
    record Release(UUID id, String version, String status, String gitTag, String commit,
            String previewBranch, String previewSha256) {}
}
