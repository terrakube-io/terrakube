package io.terrakube.registry.service.provider;

import io.terrakube.registry.service.provider.RegistryProviderClient.Connection;
import io.terrakube.registry.service.provider.RegistryProviderClient.Query;
import io.terrakube.registry.service.provider.RegistryProviderClient.SearchData;
import io.terrakube.registry.service.provider.RegistryProviderClient.SearchResponse;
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

    private RegistryProviderClient client;
    private ProviderServiceImpl providerService;

    @BeforeEach
    void setUp() {
        client = mock(RegistryProviderClient.class);
        providerService = new ProviderServiceImpl();
        providerService.registryProviderClient = client;
    }

    @Test
    void providerSearchValuesTravelAsVariablesNotInTheQuery() {
        ArgumentCaptor<Query> request = ArgumentCaptor.forClass(Query.class);
        when(client.search(request.capture())).thenReturn(emptyProviderSearch());

        providerService.getAvailableVersions("my-org", "random");
        providerService.getWarnings("my-org", "random");
        providerService.getFileInformation("my-org", "random", "3.0.1", "linux", "amd64");

        assertThat(request.getAllValues()).hasSize(3).allSatisfy(sent -> {
            assertThat(sent.query()).contains("imported").doesNotContain("my-org", "random", "accessToken");
            assertThat(sent.variables())
                    .containsEntry("organizationFilter", "name==my-org")
                    .containsEntry("providerFilter", "name==random");
        });
        assertThat(request.getAllValues().subList(0, 2)).allSatisfy(sent -> {
            assertThat(sent.query()).contains("sort: \"id\"", "after: $after", "hasNextPage", "totalRecords", "missingKey:")
                    .containsPattern("(?m)^\\s*implementation\\s*\\{")
                    .doesNotContain("keyId", "downloadUrl", "trustSignature")
                    .doesNotContainPattern("(?m)^\\s*asciiArmor\\s*$");
        });
        assertThat(request.getAllValues().get(2).variables())
                .containsEntry("versionFilter", "versionNumber==3.0.1;status!=removed")
                .containsEntry("implementationFilter", "os==linux;arch==amd64");
    }

    @Test
    void providerMethodsRejectInvalidPathSegmentsBeforeQueryingApi() {
        assertThat(providerService.getAvailableVersions("my-org", INJECTED)).isEmpty();
        assertThat(providerService.getWarnings("my-org", INJECTED)).isEmpty();
        assertThat(providerService.getFileInformation("my-org", INJECTED, "3.0.1", "linux", "amd64").getFilename()).isNull();
        assertThat(providerService.getFileInformation("my-org", "random", "3.0.1", "linux,os==*", "amd64").getFilename()).isNull();

        verifyNoInteractions(client);
    }

    private static SearchResponse emptyProviderSearch() {
        return new SearchResponse(new SearchData(new Connection<>(List.of(), null)));
    }
}
