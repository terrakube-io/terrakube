package io.terrakube.registry.service.module;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.module.SearchOrganizationModuleResponse;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.Map;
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

    private final TerrakubeClient api = mock(TerrakubeClient.class);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ownerSeesEveryVersionIncludingPreviewsAndChecksForAnEmptyLastPage() {
        var request = ArgumentCaptor.forClass(GraphQLRequest.class);
        when(api.searchOrganizationModules(request.capture())).thenAnswer(call -> {
            String after = call.<GraphQLRequest>getArgument(0).getVariables().get("after").toString();
            return page("network-id", Integer.parseInt(after), after.equals("2000") ? 0 : 500);
        });

        assertThat(ModuleVersions.list(api, "publisher", "network", "aws"))
                .hasSize(2000).doesNotHaveDuplicates().contains("2.0.0-preview.test.gabcdef123456", "1.0.1999");
        assertThat(request.getAllValues()).extracting(q -> q.getVariables().get("after"))
                .containsExactly("0", "500", "1000", "1500", "2000");
        assertThat(request.getValue().getQuery()).contains("status!=removed", "sort: \"id\"", "after: $after")
                .doesNotContain("gitTag", "commit", "accessToken");
    }

    @Test
    void repeatedPagesAndAddressReuseCannotFillTheVersionCache() {
        try (var context = new AnnotationConfigApplicationContext(ModuleServiceImplCacheTest.TestConfig.class)) {
            var client = context.getBean(TerrakubeClient.class);
            var service = context.getBean(ModuleService.class);
            var first = page("network-id", 0, 500);
            when(client.searchOrganizationModules(any())).thenReturn(first)
                    .thenReturn(first)
                    .thenReturn(first).thenReturn(page("replacement", 500, 2))
                    .thenReturn(first).thenReturn(page("network-id", 500, 2));
            for (int failure = 0; failure < 2; failure++) {
                assertThatThrownBy(() -> service.getAvailableVersions("publisher", "network", "aws"))
                        .isInstanceOf(StorageUnavailableException.class);
            }
            assertThat(service.getAvailableVersions("publisher", "network", "aws")).hasSize(502);
            assertThat(service.getAvailableVersions("publisher", "network", "aws")).hasSize(502);
            verify(client, times(6)).searchOrganizationModules(any());
        }
    }

    @Test
    void legacyDownloadsAskOnlyForTheRequestedTagAtTheResolvedIds() {
        var request = ArgumentCaptor.forClass(GraphQLRequest.class);
        when(api.searchOrganizationModules(request.capture())).thenReturn(page("network-id", 2004, 1));
        assertThat(ModuleVersions.gitTag(api, "owner-id", "network-id", "1.0.2004")).isEqualTo("v1.0.2004");
        assertThat(request.getValue().getVariables()).containsEntry("organizationFilter", "id==owner-id")
                .containsEntry("moduleFilter", "id==network-id").containsEntry("versionFilter", "version==1.0.2004");
        verify(api, never()).getAllVersionsByOrganizationIdAndModuleId(any(), any());
        assertThatThrownBy(() -> ModuleVersions.gitTag(api, "other-owner", "network-id", "1.0.2004"))
                .isInstanceOf(StorageUnavailableException.class);
    }

    private GraphQLResponse<SearchOrganizationModuleResponse> page(String moduleId, int start, int count) {
        var rows = IntStream.range(start, start + count).mapToObj(i -> {
            String name = i == 1500 ? "2.0.0-preview.test.gabcdef123456" : "1.0." + i;
            return Map.of("node", Map.of("id", "release-" + i, "version", name, "gitTag", "v" + name));
        }).toList();
        var module = Map.of("id", moduleId, "name", "network", "provider", "aws", "version", Map.of("edges", rows));
        var publisher = Map.of("id", "owner-id", "name", "publisher", "module", Map.of("edges", List.of(Map.of("node", module))));
        return mapper.convertValue(Map.of("data", Map.of("organization", Map.of("edges", List.of(Map.of("node", publisher))))),
                new TypeReference<>() {});
    }
}
