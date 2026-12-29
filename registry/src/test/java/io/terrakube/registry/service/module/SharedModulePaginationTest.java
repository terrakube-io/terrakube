package io.terrakube.registry.service.module;

import io.terrakube.client.security.CallerClassification;
import io.terrakube.client.security.CallerType;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Data;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Edge;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Grant;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.PublishedModule;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Publisher;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Release;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SharedModulePaginationTest {
    private static final Address ADDRESS = new Address("publisher", "network", "aws");
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final Grant GRANT = new Grant(UUID.randomUUID(), UUID.randomUUID());
    private static final Release FINAL = release("1.0.2004");

    private final RegistryModuleCatalogClient api = mock(RegistryModuleCatalogClient.class);
    private final ModuleAuthorizationService authorization = mock(ModuleAuthorizationService.class);
    private final Authentication token = mock(Authentication.class);
    private final CallerClassification caller = mock(CallerClassification.class);
    private final SharedModuleAccess access = new SharedModuleAccess(api, authorization, mock(ModuleArchiveHistory.class));

    @BeforeEach
    void publisher() {
        when(authorization.moduleReader(token)).thenReturn(Optional.of(caller));
        when(caller.getCallerType()).thenReturn(CallerType.OIDC_USER);
        when(authorization.hasLiveMembership(caller, GRANT.consumerId().toString())).thenReturn(true);
    }

    @Test
    void pageBoundariesCountRawRowsAndLaterPagesRecheckTheWorkingGrant() {
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenAnswer(call -> {
            var variables = call.<Query>getArgument(0).variables();
            int offset = Integer.parseInt(variables.get("after"));
            if (offset != 0) {
                assertThat(variables).containsEntry("grant", "id==" + GRANT.id());
            }
            var rows = IntStream.range(offset, Math.min(offset + 500, 2005)).mapToObj(i ->
                    release(i < 500 ? "1.0." + i + "-preview.test.gabcdef123456" : "1.0." + i)).toList();
            return page(List.of(GRANT), rows);
        });
        assertThat(access.versions(token, ADDRESS).orElseThrow())
                .hasSize(1505).doesNotHaveDuplicates().startsWith("1.0.500").endsWith("1.0.2004");
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("after"))
                .containsExactly("0", "500", "1000", "1500", "2000");
        verify(authorization).hasLiveMembership(caller, GRANT.consumerId().toString());
    }

    @Test
    void repeatedRowsLostGrantsAndPartialGraphQlResponsesCannotBecomeShortLists() {
        var rows = IntStream.range(0, 500).mapToObj(i -> release("1.0." + i)).toList();
        var first = page(List.of(GRANT), rows);
        var revoked = page(List.of(new Grant(UUID.randomUUID(), GRANT.consumerId())), List.of(FINAL));
        var partial = new Result(first.data(), List.of("Cannot paginate module_share"));
        when(api.search(any())).thenReturn(first, first, first, revoked, first, partial);
        for (int i = 0; i < 3; i++) {
            assertThat(access.versions(token, ADDRESS)).isEmpty();
        }
        verify(api, times(6)).search(any());
    }

    @Test
    void ticketAndHumanCanReachTheLastConsumerBeyondTheFirstPage() {
        var unrelated = IntStream.range(0, 500).mapToObj(i -> new Grant(UUID.randomUUID(), UUID.randomUUID())).toList();
        var first = page(unrelated, List.of(FINAL));
        var last = page(List.of(GRANT), List.of(FINAL));
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenReturn(first, last, first, last, first, first);
        var selected = access.resolve(token, ADDRESS, FINAL.version()).orElseThrow();
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding())).contains(selected);
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding())).isEmpty();
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("grantAfter"))
                .containsExactly("0", "500", "0", "500", "0", "500");
        assertThat(calls.getAllValues()).allSatisfy(q ->
                assertThat(q.variables()).containsEntry("release", "version==1.0.2004;status!=removed"));
    }

    @Test
    void runnerAndArchiveRecheckAreBoundToOneConsumerAndOneGrant() {
        when(caller.getCallerType()).thenReturn(CallerType.WORKSPACE_EXECUTOR);
        when(caller.getOrganizationId()).thenReturn(GRANT.consumerId().toString());
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenReturn(page(List.of(GRANT), List.of(FINAL)));
        var selected = access.resolve(token, ADDRESS, FINAL.version()).orElseThrow();
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding(), selected.grantId())).contains(selected);
        assertThat(calls.getAllValues().getFirst().variables()).containsEntry("grant", "consumerId==" + GRANT.consumerId());
        assertThat(calls.getAllValues().getLast().variables()).containsEntry("grant", "id==" + GRANT.id());
        verify(authorization).hasLiveMembership(caller, GRANT.consumerId().toString());
    }

    @Test
    void publisherNeedsOnlyGrantPresenceAndCannotFallBackOnAnOlderApiError() {
        var calls = ArgumentCaptor.forClass(Query.class);
        var current = page(List.of(GRANT), List.of(FINAL));
        when(api.search(calls.capture())).thenReturn(current, new Result(current.data(), List.of("Cannot paginate module_share")));
        assertThat(access.publication("publisher", "network", "aws", FINAL.version()).orElseThrow().tag()).isNotNull();
        assertThat(calls.getValue().variables()).containsEntry("grantLimit", "1").containsEntry("release", "version==1.0.2004");
        assertThatThrownBy(() -> access.publication("publisher", "network", "aws", FINAL.version()))
                .isInstanceOf(StorageUnavailableException.class);
    }

    private static Release release(String version) {
        return new Release(UUID.randomUUID(), version, "active", "v" + version, "a".repeat(40), null, null);
    }

    private static Result page(List<Grant> grants, List<Release> versions) {
        var module = new PublishedModule(MODULE, "network", "aws", null, null, edges(grants), edges(versions));
        return new Result(new Data(edges(List.of(new Publisher(OWNER, "publisher", edges(List.of(module)))))), List.of());
    }

    private static <T> Connection<T> edges(List<T> items) {
        return new Connection<>(items.stream().map(Edge::new).toList());
    }
}
