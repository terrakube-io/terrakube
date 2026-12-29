package io.terrakube.registry.service.module;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Result;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModuleVersionsTest {

    private static final UUID MODULE = UUID.randomUUID();
    private static final UUID OWNER = UUID.randomUUID();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ownerSeesEveryVersionIncludingPreviewsWithoutRequestingAnEmptyLastPage() {
        var api = mock(RegistryModuleCatalogClient.class);
        var request = ArgumentCaptor.forClass(Query.class);
        when(api.search(request.capture())).thenAnswer(call -> {
            String after = call.<Query>getArgument(0).variables().get("after");
            return page(MODULE, Integer.parseInt(after), 500, 2000);
        });

        assertThat(ModuleVersions.list(api, "publisher", "network", "aws"))
                .hasSize(2000).doesNotHaveDuplicates().contains("2.0.0-preview.test.gabcdef123456", "1.0.1999");
        assertThat(request.getAllValues()).extracting(q -> q.variables().get("after"))
                .containsExactly("0", "500", "1000", "1500");
        assertThat(request.getValue().query()).contains("status!=removed", "sort: \"id\"", "after: $after", "totalRecords")
                .doesNotContain("gitTag", "commit", "accessToken");
    }

    @Test
    void repeatedPagesAddressReuseAndChangedTotalsCannotFillTheVersionCache() {
        try (var context = new AnnotationConfigApplicationContext(ModuleServiceImplCacheTest.TestConfig.class)) {
            var client = context.getBean(RegistryModuleCatalogClient.class);
            var service = context.getBean(ModuleService.class);
            var repeated = page(MODULE, 0, 500, 1000);
            var first = page(MODULE, 0, 500, 502);
            when(client.search(any())).thenReturn(repeated, repeated,
                    first, page(UUID.randomUUID(), 500, 2, 502),
                    first, page(MODULE, 501, 1, 501), // An earlier removal shifted row 500 behind the cursor.
                    first, page(MODULE, 500, 1, 502),
                    first, page(MODULE, 500, 2, 502));
            for (int failure = 0; failure < 4; failure++) {
                assertThatThrownBy(() -> service.getAvailableVersions("publisher", "network", "aws"))
                        .isInstanceOf(StorageUnavailableException.class);
            }
            assertThat(service.getAvailableVersions("publisher", "network", "aws")).hasSize(502);
            assertThat(service.getAvailableVersions("publisher", "network", "aws")).hasSize(502);
            verify(client, times(10)).search(any());
        }
    }

    @Test
    void legacyDownloadsAskOnlyForTheRequestedTagAtTheResolvedIds() throws Exception {
        var api = mock(TerrakubeClient.class);
        var request = ArgumentCaptor.forClass(GraphQLRequest.class);
        when(api.searchOrganizationModules(request.capture())).thenReturn(mapper.readValue("""
                {"data":{"organization":{"edges":[{"node":{"id":"owner-id","module":{"edges":[{"node":{
                    "id":"network-id","version":{"edges":[{"node":{"version":"1.0.2004","gitTag":"v1.0.2004"}}]}
                }}]}}}]}}}
                """, new TypeReference<>() {}));
        assertThat(ModuleVersions.gitTag(api, "owner-id", "network-id", "1.0.2004")).isEqualTo("v1.0.2004");
        assertThat(request.getValue().getVariables()).containsEntry("organizationFilter", "id==owner-id")
                .containsEntry("moduleFilter", "id==network-id").containsEntry("versionFilter", "version==1.0.2004");
        verify(api, never()).getAllVersionsByOrganizationIdAndModuleId(any(), any());
        assertThatThrownBy(() -> ModuleVersions.gitTag(api, "other-owner", "network-id", "1.0.2004"))
                .isInstanceOf(StorageUnavailableException.class);
    }

    private Result page(UUID moduleId, int start, int count, int total) {
        var rows = IntStream.range(start, start + count).mapToObj(i -> {
            String name = i == 1500 ? "2.0.0-preview.test.gabcdef123456" : "1.0." + i;
            return Map.of("node", Map.of("id", new UUID(0, i), "version", name));
        }).toList();
        var module = Map.of("id", moduleId, "name", "network", "provider", "aws", "version",
                Map.of("edges", rows, "pageInfo", Map.of("totalRecords", total)));
        var publisher = Map.of("id", OWNER, "name", "publisher", "module", Map.of("edges", List.of(Map.of("node", module))));
        return mapper.convertValue(Map.of("data", Map.of("organization", Map.of("edges", List.of(Map.of("node", publisher))))),
                Result.class);
    }
}
