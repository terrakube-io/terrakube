package io.terrakube.registry.service.search;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.organization.OrganizationNode;
import io.terrakube.client.model.graphql.queries.search.organization.SearchOrganizationResponse;
import io.terrakube.registry.configuration.CacheConfig;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@AllArgsConstructor
@Slf4j
@Service
public class CommonSearchService {

    TerrakubeClient terrakubeClient;

    // The organization name travels as a GraphQL variable so it can never alter the query structure.
    public static final String SEARCH_ORGANIZATION_GRAPHQL = """
            query ($organizationFilter: String) {
              organization(filter: $organizationFilter) {
                edges {
                  node {
                    id
                    name
                  }
                }
              }
            }
            """;

    // No sync: it cannot be combined with unless, and a missing organization must be looked up again.
    @Cacheable(cacheNames = CacheConfig.ORGANIZATION_ID_CACHE, unless = "#result == null")
    public String getOrganizationId(String organizationName) {
        if (!RegistryPathValidator.isValidIdentifier(organizationName)) {
            log.warn("Rejected invalid organization identifier: {}", organizationName);
            return null;
        }

        GraphQLRequest query = new GraphQLRequest(SEARCH_ORGANIZATION_GRAPHQL,
                Map.of("organizationFilter", "name==" + organizationName));
        GraphQLResponse<SearchOrganizationResponse> response = terrakubeClient.searchOrganization(query);
        if (response == null
                || response.getData() == null
                || response.getData().getOrganization() == null
                || response.getData().getOrganization().getEdges() == null) {
            return null;
        }

        List<OrganizationNode> matchingNodes = response.getData().getOrganization().getEdges().stream()
                .map(edge -> edge != null ? edge.getNode() : null)
                .filter(node -> node != null && organizationName.equals(node.getName()))
                .toList();

        if (matchingNodes.size() != 1) {
            log.warn("Expected exactly 1 organization matching '{}', found {}", organizationName, matchingNodes.size());
            return null;
        }

        OrganizationNode organizationNode = matchingNodes.get(0);
        log.info("API response: Organization: {} Id: {}", organizationNode.getName(), organizationNode.getId());
        return organizationNode.getId();
    }
}
