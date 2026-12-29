package io.terrakube.registry.service.module;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.module.SearchOrganizationModuleResponse;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.cache.RegistryChangeClient;
import io.terrakube.registry.service.cache.RegistryChangeClient.Change;
import io.terrakube.registry.service.cache.RegistryChangeClient.Page;
import io.terrakube.registry.service.cache.RegistryChangePoller;
import io.terrakube.registry.service.provider.ProviderService;
import io.terrakube.registry.service.provider.ProviderServiceImpl;
import io.terrakube.registry.service.provider.RegistryProviderClient;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RegistryOwnershipCacheTest {

    @Test
    void movingOnlyTheOwnerRefreshesBothAddressesOnEveryReplica() throws Exception {
        var feed = mock(RegistryChangeClient.class);
        UUID start = UUID.randomUUID();
        when(feed.changes(null)).thenReturn(new Page(start, true, List.of()));
        when(feed.changes(start)).thenReturn(new Page(UUID.randomUUID(), false, List.of(
                new Change("module", "source", "network", "aws"),
                new Change("module", "target", "network", "aws"),
                new Change("provider", "source", "internal", null),
                new Change("provider", "target", "internal", null))));

        try (var first = replica(); var second = replica()) {
            var firstPoller = new RegistryChangePoller(feed, first.getBean(RegistryCacheKeys.class));
            var secondPoller = new RegistryChangePoller(feed, second.getBean(RegistryCacheKeys.class));
            for (var replica : List.of(first, second)) {
                serve(replica, "source");
                // Activate the feed before warming both the positive and negative entries.
                replica.getBean(ModuleService.class).getAvailableVersions("source", "network", "aws");
            }
            firstPoller.poll();
            secondPoller.poll();
            for (var replica : List.of(first, second)) {
                checkOwner(replica, "source", "target");
                serve(replica, "target");
            }
            firstPoller.poll();
            checkOwner(first, "target", "source");
            checkOwner(second, "source", "target");
            secondPoller.poll();
            checkOwner(second, "target", "source");
            verify(feed, times(2)).changes(start);
        }
    }

    private static AnnotationConfigApplicationContext replica() {
        var context = new AnnotationConfigApplicationContext();
        context.register(ModuleServiceImplCacheTest.TestConfig.class, ProviderServiceImpl.class);
        context.registerBean(RegistryProviderClient.class, () -> mock(RegistryProviderClient.class));
        context.refresh();
        return context;
    }

    private static void checkOwner(AnnotationConfigApplicationContext replica, String owner, String absent) {
        var modules = replica.getBean(ModuleService.class);
        var providers = replica.getBean(ProviderService.class);
        assertThat(modules.getAvailableVersions(owner, "network", "aws")).containsExactly("1.0.0");
        assertThat(modules.getAvailableVersions(absent, "network", "aws")).isEmpty();
        assertThat(providers.getAvailableVersions(owner, "internal")).singleElement()
                .satisfies(release -> assertThat(release.getVersion()).isEqualTo("1.0.0"));
        assertThat(providers.getAvailableVersions(absent, "internal")).isEmpty();
    }

    private static void serve(AnnotationConfigApplicationContext replica, String owner) throws Exception {
        var mapper = new ObjectMapper();
        GraphQLResponse<SearchOrganizationModuleResponse> modules = mapper.readValue("""
                {"data":{"organization":{"edges":[{"node":{"name":"%s","module":{"edges":[{"node":{
                    "name":"network","provider":"aws","version":{"edges":[{"node":{"version":"1.0.0"}}]}
                }}]}}}]}}}
                """.formatted(owner), new TypeReference<>() {});
        when(replica.getBean(TerrakubeClient.class).searchOrganizationModules(any())).thenReturn(modules);

        var providers = mapper.readValue("""
                {"data":{"organization":{"edges":[{"node":{"name":"%s","provider":{"edges":[{"node":{
                    "name":"internal","version":{"edges":[{"node":{"versionNumber":"1.0.0","protocols":"5.0"}}]}
                }}]}}}]}}}
                """.formatted(owner), RegistryProviderClient.SearchResponse.class);
        var empty = new RegistryProviderClient.SearchResponse(new RegistryProviderClient.SearchData(null));
        var api = replica.getBean(RegistryProviderClient.class);
        doAnswer(call -> {
            RegistryProviderClient.Query query = call.getArgument(0);
            return ("name==" + owner).equals(query.variables().get("organizationFilter")) ? providers : empty;
        }).when(api).search(any());
    }
}
