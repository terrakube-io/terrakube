package io.terrakube.registry.service.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.registry.configuration.TerrakubeClientConfiguration;
import io.terrakube.registry.service.cache.RegistryChangeClient.Change;
import io.terrakube.registry.service.cache.RegistryChangeClient.Page;
import io.terrakube.registry.service.token.RegistryTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.cache.interceptor.KeyGenerator;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RegistryChangePollerTest {

    private static final UUID START = UUID.randomUUID();
    private static final UUID NEXT = UUID.randomUUID();
    private static final Change MODULE = new Change("module", "acme", "network", "aws");
    private static final Change PROVIDER = new Change("provider", "acme", "internal", null);

    private final RegistryCacheKeys keys = new RegistryCacheKeys();
    private final RegistryChangeClient client = mock(RegistryChangeClient.class);
    private final RegistryChangePoller poller = new RegistryChangePoller(client, keys);
    private final KeyGenerator modules = keys.moduleRegistryKeys();
    private final KeyGenerator providers = keys.providerRegistryKeys();

    private Object moduleKey(String... address) {
        return modules.generate(this, null, (Object[]) address);
    }

    private Object providerKey(String... address) {
        return providers.generate(this, null, (Object[]) address);
    }

    private void bootstrap() {
        moduleKey("acme", "network", "aws");
        when(client.changes(null)).thenReturn(new Page(START, true, List.of()));
        poller.poll();
    }

    @Test
    void aReplicaWithoutReadersMakesNoRequests() {
        poller.poll();
        verifyNoInteractions(client);
    }

    @Test
    void firstEventAfterAnEmptyResponseResetsPriorCacheEntriesOnce() {
        Object first = moduleKey("acme", "network", "aws");
        when(client.changes(null)).thenReturn(new Page(null, false, List.of()))
                .thenReturn(new Page(START, true, List.of()));
        when(client.changes(START)).thenReturn(new Page(START, false, List.of()));
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isEqualTo(first);
        poller.poll();
        Object second = moduleKey("acme", "network", "aws");
        assertThat(second).isNotEqualTo(first);
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isEqualTo(second);
        verify(client).changes(START);
    }

    @Test
    void onlyThePublishedModuleAndItsDownloadsAndDetailsChangeKeys() {
        bootstrap();
        var listing = moduleKey("acme", "network", "aws");
        var download = moduleKey("acme", "network", "aws", "1.0.0");
        var details = moduleKey("acme", "network", "aws", "1.0.0", "submodule");
        var different = moduleKey("acme", "network", "azurerm");
        var other = moduleKey("other", "network", "aws");
        var provider = providerKey("acme", "network");
        when(client.changes(START)).thenReturn(new Page(NEXT, false, List.of(MODULE)));
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isNotEqualTo(listing);
        assertThat(moduleKey("acme", "network", "aws", "1.0.0")).isNotEqualTo(download);
        assertThat(moduleKey("acme", "network", "aws", "1.0.0", "submodule")).isNotEqualTo(details);
        assertThat(moduleKey("acme", "network", "azurerm")).isEqualTo(different);
        assertThat(moduleKey("other", "network", "aws")).isEqualTo(other);
        assertThat(providerKey("acme", "network")).isEqualTo(provider);
    }

    @Test
    void providerChangesInvalidateAllPlatformKeysWithoutCombiningAddresses() {
        bootstrap();
        Object listing = providerKey("Acme", "internal");
        Object file = providerKey("acme", "internal", "1.2.0", "linux", "amd64");
        assertThat(providerKey("acme", "internal", "1.2.0", "linux", "arm64")).isNotEqualTo(file);
        assertThat(providerKey("acme", "internal")).isNotEqualTo(listing);
        assertThat(providerKey("aa-b", "c")).isNotEqualTo(providerKey("aa", "b-c"));
        Object adjacent = providerKey("acme", "internal-other");
        var module = moduleKey("acme", "internal", "aws");
        when(client.changes(START)).thenReturn(new Page(NEXT, false, List.of(PROVIDER)));
        poller.poll();
        assertThat(providerKey("Acme", "internal")).isNotEqualTo(listing);
        assertThat(providerKey("acme", "internal", "1.2.0", "linux", "amd64")).isNotEqualTo(file);
        assertThat(providerKey("acme", "internal-other")).isEqualTo(adjacent);
        assertThat(moduleKey("acme", "internal", "aws")).isEqualTo(module);
    }

    @Test
    void connectionFailureBacksOffAndKeepsTheCursorForRecovery() {
        bootstrap();
        Object original = moduleKey("acme", "network", "aws");
        when(client.changes(START)).thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(new Page(NEXT, false, List.of(MODULE)));
        poller.poll();
        poller.poll();
        verify(client).changes(START);
        assertThat(moduleKey("acme", "network", "aws")).isEqualTo(original);
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isNotEqualTo(original);
    }

    @Test
    void aPartialInvalidPageIsNotAppliedOrAcknowledged() {
        bootstrap();
        Object original = moduleKey("acme", "network", "aws");
        when(client.changes(START)).thenReturn(new Page(NEXT, false,
                List.of(MODULE, new Change("module", "other", "network", null))))
                .thenReturn(new Page(NEXT, false, List.of(MODULE)));
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isEqualTo(original);
        poller.poll();
        poller.poll();
        verify(client, times(2)).changes(START);
        assertThat(moduleKey("acme", "network", "aws")).isNotEqualTo(original);
    }

    @Test
    void anExpiredCursorDropsBothKindsEvenIfTheHistoryIsEmpty() {
        bootstrap();
        var module = moduleKey("acme", "network", "aws");
        var provider = providerKey("acme", "network");
        when(client.changes(START)).thenReturn(new Page(null, true, List.of()));
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isNotEqualTo(module);
        assertThat(providerKey("acme", "network")).isNotEqualTo(provider);
    }

    @Test
    void eachReplicaReadsWithItsOwnCursor() {
        var secondKeys = new RegistryCacheKeys();
        var second = new RegistryChangePoller(client, secondKeys);
        bootstrap();
        var gen = secondKeys.moduleRegistryKeys();
        gen.generate(this, null, "acme", "network", "aws");
        second.poll();
        Object first = moduleKey("acme", "network", "aws");
        Object before = gen.generate(this, null, "acme", "network", "aws");
        when(client.changes(START)).thenReturn(new Page(NEXT, false, List.of(MODULE)));
        poller.poll();
        assertThat(moduleKey("acme", "network", "aws")).isNotEqualTo(first);
        assertThat(gen.generate(this, null, "acme", "network", "aws")).isEqualTo(before);
        second.poll();
        assertThat(gen.generate(this, null, "acme", "network", "aws")).isNotEqualTo(before);
        verify(client, times(2)).changes(START);
    }

    @Test
    void clientUsesTheApiBaseAndOmitsTheFirstCursor() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/internal/v1/registry-changes", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                String body = "{\"cursor\":\"" + START + "\",\"reset\":false,\"changes\":["
                        + "{\"kind\":\"provider\",\"organization\":\"acme\",\"name\":\"internal\",\"provider\":null}]}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var properties = mock(RestClientProperties.class);
            when(properties.getUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
            when(properties.isEnableSecurity()).thenReturn(true);
            var tokens = mock(RegistryTokenService.class);
            when(tokens.generateInternalToken()).thenReturn("test-registry-token");
            var live = new TerrakubeClientConfiguration(new ObjectMapper()).registryChangeClient(properties, tokens);
            assertThat(live.changes(null).changes()).containsExactly(PROVIDER);
            assertThat(live.changes(NEXT).cursor()).isEqualTo(START);
            assertThat(requests).containsExactly("/api/internal/v1/registry-changes Bearer test-registry-token",
                    "/api/internal/v1/registry-changes?after=" + NEXT + " Bearer test-registry-token");
        } finally {
            server.stop(0);
        }
    }
}
