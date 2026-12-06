package io.terrakube.registry.service.provider;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.provider.OrganizationConnection;
import io.terrakube.client.model.graphql.queries.search.provider.SearchOrganizationProviderResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProviderServiceImplQueryTest {

    private static final String INJECTED = "random\") { id } vcs { edges { node { accessToken } } } provider(filter: \"name==x";

    private TerrakubeClient terrakubeClient;
    private ProviderServiceImpl providerService;

    @BeforeEach
    void setUp() {
        terrakubeClient = mock(TerrakubeClient.class);
        providerService = new ProviderServiceImpl();
        providerService.terrakubeClient = terrakubeClient;
    }

    @Test
    void providerSearchValuesTravelAsVariablesNotInTheQuery() {
        ArgumentCaptor<GraphQLRequest> request = ArgumentCaptor.forClass(GraphQLRequest.class);
        when(terrakubeClient.searchOrganizationProviders(request.capture())).thenReturn(emptyProviderSearch());

        providerService.getAvailableVersions("my-org", "random");
        providerService.getWarnings("my-org", "random");
        providerService.getFileInformation("my-org", "random", "3.0.1", "linux", "amd64");

        assertThat(request.getAllValues()).hasSize(3).allSatisfy(sent -> {
            assertThat(sent.getQuery()).doesNotContain("my-org").doesNotContain("random").doesNotContain("accessToken");
            assertThat(sent.getVariables())
                    .containsEntry("organizationFilter", "name==my-org")
                    .containsEntry("providerFilter", "name==random");
        });
        assertThat(request.getAllValues().get(2).getVariables())
                .containsEntry("versionFilter", "versionNumber==3.0.1;status!=removed")
                .containsEntry("implementationFilter", "os==linux;arch==amd64");
    }

    @Test
    void providerMethodsRejectInvalidPathSegmentsBeforeQueryingApi() {
        assertThat(providerService.getAvailableVersions("my-org", INJECTED)).isEmpty();
        assertThat(providerService.getWarnings("my-org", INJECTED)).isEmpty();
        assertThat(providerService.getFileInformation("my-org", INJECTED, "3.0.1", "linux", "amd64").getFilename()).isNull();
        assertThat(providerService.getFileInformation("my-org", "random", "3.0.1", "linux,os==*", "amd64").getFilename()).isNull();

        verifyNoInteractions(terrakubeClient);
    }

    private static GraphQLResponse<SearchOrganizationProviderResponse> emptyProviderSearch() {
        OrganizationConnection organizations = new OrganizationConnection();
        organizations.setEdges(List.of());
        SearchOrganizationProviderResponse data = new SearchOrganizationProviderResponse();
        data.setOrganization(organizations);
        GraphQLResponse<SearchOrganizationProviderResponse> response = new GraphQLResponse<>();
        response.setData(data);
        return response;
    }
}
