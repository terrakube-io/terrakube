package io.terrakube.registry.service.module;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.module.OrganizationConnection;
import io.terrakube.client.model.graphql.queries.search.module.SearchOrganizationModuleResponse;
import io.terrakube.client.model.organization.module.Module;
import io.terrakube.client.model.organization.module.ModuleAttributes;
import io.terrakube.client.model.organization.module.Relationships;
import io.terrakube.client.model.organization.module.SshData;
import io.terrakube.client.model.organization.vcs.Vcs;
import io.terrakube.client.model.organization.vcs.VcsAttributes;
import io.terrakube.client.model.organization.workspace.VcsData;
import io.terrakube.client.model.response.Response;
import io.terrakube.common.storage.ModuleArchivePath;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.cache.RegistryChangeClient;
import io.terrakube.registry.service.cache.RegistryChangePoller;
import io.terrakube.registry.service.search.CommonSearchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.terrakube.registry.service.module.ModuleVersionResponses.COMMIT;
import static io.terrakube.registry.service.module.ModuleVersionResponses.ROW;
import static io.terrakube.registry.service.module.ModuleVersionResponses.response;
import static io.terrakube.registry.service.module.ModuleVersionResponses.version;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Verifies the coalescing to ModuleServiceImpl#getModuleArchive: a burst of
// concurrent requests for the same not-yet-cached module version must coalesce into a single
// resolution, not one call per concurrent request (the thundering-herd goal of the module-download
// resilience design). Uses a real Spring cache-AOP context (not a plain Mockito unit test) because
// sync = true is enforced by the Caffeine-backed cache proxy, not by application code.
class ModuleServiceImplCacheTest {

    private static final int CONCURRENT_REQUESTS = 20;

    private AnnotationConfigApplicationContext context;

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Configuration
    @EnableCaching
    @Import(RegistryCacheKeys.class)
    static class TestConfig {
        @Bean
        CacheConfig cacheConfig() {
            return new CacheConfig();
        }

        @Bean
        OpenRegistryProperties openRegistryProperties() {
            OpenRegistryProperties properties = new OpenRegistryProperties();
            properties.setModuleVersionsCacheTtlSeconds(600);
            return properties;
        }

        @Bean
        org.springframework.cache.CacheManager cacheManager(CacheConfig cacheConfig,
                OpenRegistryProperties openRegistryProperties) {
            org.springframework.cache.CacheManager real = cacheConfig.cacheManager(openRegistryProperties);
            // The mocked CommonSearchService keeps its @Cacheable; its cache is turned off so verify() reaches the mock.
            return new org.springframework.cache.CacheManager() {
                @Override
                public org.springframework.cache.Cache getCache(String name) {
                    return CacheConfig.ORGANIZATION_ID_CACHE.equals(name)
                            ? new org.springframework.cache.support.NoOpCache(name) : real.getCache(name);
                }

                @Override
                public java.util.Collection<String> getCacheNames() {
                    return real.getCacheNames();
                }
            };
        }

        @Bean
        TerrakubeClient terrakubeClient() {
            return mock(TerrakubeClient.class);
        }

        @Bean
        CommonSearchService commonSearchService() {
            return mock(CommonSearchService.class);
        }

        @Bean
        StorageService storageService() {
            return mock(StorageService.class);
        }

        @Bean
        RegistryVcsClient registryVcsClient() {
            return mock(RegistryVcsClient.class);
        }

        @Bean
        RegistryModuleClient registryModuleClient() {
            RegistryModuleClient client = mock(RegistryModuleClient.class);
            when(client.search(any())).thenReturn(response("org", "module", null, version(ROW, COMMIT, "active")));
            return client;
        }

        @Bean
        ModuleServiceImpl moduleService(TerrakubeClient terrakubeClient, StorageService storageService,
                CommonSearchService commonSearchService, RegistryVcsClient registryVcsClient,
                RegistryModuleClient registryModuleClient, org.springframework.cache.CacheManager cacheManager,
                RegistryCacheKeys registryCacheKeys) {
            return new ModuleServiceImpl(terrakubeClient, storageService, commonSearchService, registryVcsClient,
                    registryModuleClient, cacheManager, registryCacheKeys);
        }
    }

    @Test
    void concurrentCacheMissesResolveOnce() throws Exception {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        CommonSearchService commonSearchService = context.getBean(CommonSearchService.class);
        StorageService storageService = context.getBean(StorageService.class);
        ModuleService moduleService = context.getBean(ModuleService.class);

        CountDownLatch resolving = new CountDownLatch(1);
        when(commonSearchService.getOrganizationId("org")).thenAnswer(invocation -> {
            resolving.countDown();
            // Widens the race window so concurrent callers pile up while resolution is in flight.
            Thread.sleep(300);
            return "org-id";
        });

        Module module = new Module();
        module.setId("module-id");
        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource("git::https://example.com/org/module.git");
        attributes.setFolder(null);
        attributes.setTagPrefix(null);
        module.setAttributes(attributes);
        Relationships relationships = new Relationships();
        relationships.setVcs(new VcsData());
        relationships.setSsh(new SshData());
        module.setRelationships(relationships);

        Response<List<Module>> moduleResponse = new Response<>();
        moduleResponse.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "module", "aws")).thenReturn(moduleResponse);


        AtomicBoolean stored = new AtomicBoolean();
        when(storageService.moduleExists("org", "module", "aws", ModuleArchivePath.of("1.0.0", ROW, COMMIT, null))).thenAnswer(invocation -> stored.get());
        when(storageService.searchModule(anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            stored.set(true);
            return "https://registry.example.com/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip";
        });

        int threadCount = CONCURRENT_REQUESTS;
        ExecutorService executorService = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            boolean first = i == 0;
            executorService.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    if (!first) {
                        resolving.await();
                    }
                    moduleService.getModuleArchive("org", "module", "aws", "1.0.0");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
        startLatch.countDown();
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS));
        executorService.shutdown();

        verify(commonSearchService, times(1)).getOrganizationId("org");
        verify(terrakubeClient, times(1)).getModuleByNameAndProvider("org-id", "module", "aws");
        verify(storageService, times(1)).searchModule(anyString(), anyString(), anyString(), any());
    }

    @Test
    void cacheHitMakesNoFurtherCalls() throws Exception {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        CommonSearchService commonSearchService = context.getBean(CommonSearchService.class);
        StorageService storageService = context.getBean(StorageService.class);
        ModuleService moduleService = context.getBean(ModuleService.class);

        when(commonSearchService.getOrganizationId("org")).thenReturn("org-id");

        Module module = new Module();
        module.setId("module-id");
        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource("git::https://example.com/org/module.git");
        module.setAttributes(attributes);
        Relationships relationships = new Relationships();
        relationships.setVcs(new VcsData());
        relationships.setSsh(new SshData());
        module.setRelationships(relationships);

        Response<List<Module>> moduleResponse = new Response<>();
        moduleResponse.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "module", "aws")).thenReturn(moduleResponse);


        when(storageService.searchModule(anyString(), anyString(), anyString(), any()))
                .thenReturn("https://registry.example.com/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip");

        when(storageService.moduleExists(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        ModuleArchive first = moduleService.getModuleArchive("org", "module", "aws", "1.0.0");
        ModuleArchive second = moduleService.getModuleArchive("org", "module", "aws", "1.0.0");

        assertEquals(first, second);
        verify(commonSearchService, times(1)).getOrganizationId("org");
        verify(terrakubeClient, times(1)).getModuleByNameAndProvider(anyString(), anyString(), anyString());
        verify(storageService, times(1)).searchModule(anyString(), anyString(), anyString(), any());
    }

    @Test
    void vcsIsFetchedOncePerPathResolution() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        CommonSearchService commonSearchService = context.getBean(CommonSearchService.class);
        StorageService storageService = context.getBean(StorageService.class);
        RegistryVcsClient registryVcsClient = context.getBean(RegistryVcsClient.class);
        ModuleService moduleService = context.getBean(ModuleService.class);

        when(commonSearchService.getOrganizationId("org")).thenReturn("org-id");

        Vcs vcs = new Vcs();
        vcs.setId("vcs-id");
        RegistryVcsClient.VcsAttributes vcsAttributes = new RegistryVcsClient.VcsAttributes(
                "github", null, null, "token", "GITHUB", "OAUTH", "https://github.com", "https://api.github.com");
        when(registryVcsClient.getVcsById("org-id", "vcs-id"))
                .thenReturn(new RegistryVcsClient.VcsResponse(new RegistryVcsClient.VcsData("vcs-id", "vcs", vcsAttributes)));

        Module module = new Module();
        module.setId("module-id");
        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource("https://github.com/org/module.git");
        module.setAttributes(attributes);
        Relationships relationships = new Relationships();
        VcsData vcsData = new VcsData();
        vcsData.setData(vcs);
        relationships.setVcs(vcsData);
        relationships.setSsh(new SshData());
        module.setRelationships(relationships);

        Response<List<Module>> moduleResponse = new Response<>();
        moduleResponse.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "module", "aws")).thenReturn(moduleResponse);

        org.mockito.ArgumentCaptor<io.terrakube.registry.service.git.ModuleVersionDownload> captor =
                org.mockito.ArgumentCaptor.forClass(io.terrakube.registry.service.git.ModuleVersionDownload.class);
        when(storageService.searchModule(anyString(), anyString(), anyString(), captor.capture()))
                .thenReturn("https://registry.example.com/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip");

        moduleService.getModuleArchive("org", "module", "aws", "1.0.0");

        verify(registryVcsClient, times(1)).getVcsById("org-id", "vcs-id");
        assertEquals("token", captor.getValue().accessToken());
    }

    @Test
    void aVersionWithoutGitTagOrCommitIsPackedWithoutACheck() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        when(context.getBean(RegistryModuleClient.class).search(any())).thenReturn(response("org", "module", "modules/vpc",
                new RegistryModuleClient.Version(ROW, "1.0.0", "0000000", null, "active", null)));
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        CommonSearchService commonSearchService = context.getBean(CommonSearchService.class);
        StorageService storageService = context.getBean(StorageService.class);
        ModuleService moduleService = context.getBean(ModuleService.class);

        when(commonSearchService.getOrganizationId("org")).thenReturn("org-id");

        Module module = new Module();
        module.setId("module-id");
        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource("git::https://example.com/org/module.git");
        module.setAttributes(attributes);
        Relationships relationships = new Relationships();
        relationships.setVcs(new VcsData());
        relationships.setSsh(new SshData());
        module.setRelationships(relationships);

        Response<List<Module>> moduleResponse = new Response<>();
        moduleResponse.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "module", "aws")).thenReturn(moduleResponse);


        org.mockito.ArgumentCaptor<io.terrakube.registry.service.git.ModuleVersionDownload> captor =
                org.mockito.ArgumentCaptor.forClass(io.terrakube.registry.service.git.ModuleVersionDownload.class);
        when(storageService.searchModule(anyString(), anyString(), anyString(), captor.capture()))
                .thenReturn("https://registry.example.com/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip");

        ModuleArchive result = moduleService.getModuleArchive("org", "module", "aws", "1.0.0");

        assertEquals("https://registry.example.com/terraform/modules/v1/download/org/module/aws/1.0.0/module.zip", result.downloadUrl());
        org.junit.jupiter.api.Assertions.assertNull(captor.getValue().gitTag());
        org.junit.jupiter.api.Assertions.assertNull(captor.getValue().commit());
        assertEquals("modules/vpc", captor.getValue().folder());
        assertEquals(ModuleArchivePath.of("1.0.0", ROW, null, "modules/vpc"), captor.getValue().archive());
        assertEquals(captor.getValue().archive(), result.key());
    }

    @Test
    void evictingTheVersionListMakesTheNextLookupAskTheApiAgain() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        ModuleService moduleService = context.getBean(ModuleService.class);

        OrganizationConnection organizations = new OrganizationConnection();
        organizations.setEdges(List.of());
        SearchOrganizationModuleResponse search = new SearchOrganizationModuleResponse();
        search.setOrganization(organizations);
        GraphQLResponse<SearchOrganizationModuleResponse> response = new GraphQLResponse<>();
        response.setData(search);
        when(terrakubeClient.searchOrganizationModules(any())).thenReturn(response);

        moduleService.getAvailableVersions("org", "module", "aws");
        moduleService.getAvailableVersions("org", "module", "aws");
        verify(terrakubeClient, times(1)).searchOrganizationModules(any());

        moduleService.evictAvailableVersions("org", "module", "aws");
        moduleService.getAvailableVersions("org", "module", "aws");
        verify(terrakubeClient, times(2)).searchOrganizationModules(any());
    }

    private static GraphQLResponse<SearchOrganizationModuleResponse> noVersions() {
        OrganizationConnection organizations = new OrganizationConnection();
        organizations.setEdges(List.of());
        SearchOrganizationModuleResponse search = new SearchOrganizationModuleResponse();
        search.setOrganization(organizations);
        GraphQLResponse<SearchOrganizationModuleResponse> response = new GraphQLResponse<>();
        response.setData(search);
        return response;
    }

    @Test
    void namesThatJoinToTheSameStringDoNotShareACacheEntry() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        ModuleService moduleService = context.getBean(ModuleService.class);
        when(terrakubeClient.searchOrganizationModules(any())).thenReturn(noVersions());

        moduleService.getAvailableVersions("a-b", "c", "aws");
        moduleService.getAvailableVersions("a", "b-c", "aws");
        moduleService.isVersionRemoved("a-b", "c", "aws", "1.0.0");
        moduleService.isVersionRemoved("a", "b-c", "aws", "1.0.0");

        verify(terrakubeClient, times(2)).searchOrganizationModules(any());
        verify(context.getBean(RegistryModuleClient.class), times(2)).search(any());
    }

    @Test
    void aLateResponseCannotRefillTheCacheAfterPublication() throws Exception {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient api = context.getBean(TerrakubeClient.class);
        ModuleService modules = context.getBean(ModuleService.class);
        RegistryCacheKeys keys = context.getBean(RegistryCacheKeys.class);
        RegistryChangeClient changes = mock(RegistryChangeClient.class);
        RegistryChangePoller poller = new RegistryChangePoller(changes, keys);

        // A different address activates the feed and must keep its warm entry.
        UUID cursor = UUID.randomUUID();
        when(changes.changes(null)).thenReturn(new RegistryChangeClient.Page(cursor, true, List.of()));
        when(changes.changes(cursor)).thenReturn(new RegistryChangeClient.Page(UUID.randomUUID(), false,
                List.of(new RegistryChangeClient.Change("module", "org", "module", "aws"))));
        when(api.searchOrganizationModules(any())).thenReturn(noVersions());
        modules.getAvailableVersions("org", "other", "aws");
        poller.poll();
        modules.getAvailableVersions("org", "other", "aws");

        GraphQLResponse<SearchOrganizationModuleResponse> published = new ObjectMapper().readValue("""
                {"data":{"organization":{"edges":[{"node":{"name":"org","module":{"edges":[{"node":{
                    "name":"module","provider":"aws","version":{"edges":[{"node":{"version":"1.0.0"}}]}
                }}]}}}]}}}
                """, new TypeReference<>() {});
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(api.searchOrganizationModules(any())).thenAnswer(invocation -> {
            started.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return noVersions();
        }).thenReturn(published);

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var old = executor.submit(() -> modules.getAvailableVersions("org", "module", "aws"));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                poller.poll();
            } finally {
                finish.countDown();
            }
            assertEquals(List.of(), old.get(10, TimeUnit.SECONDS));
        }
        assertEquals(List.of("1.0.0"), modules.getAvailableVersions("org", "module", "aws"));
        assertEquals(List.of("1.0.0"), modules.getAvailableVersions("org", "module", "aws"));
        assertEquals(List.of(), modules.getAvailableVersions("org", "other", "aws"));
        verify(api, times(4)).searchOrganizationModules(any());
    }

    @Test
    void concurrentVersionListMissesQueryTheApiOnce() throws Exception {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
        CommonSearchService commonSearchService = context.getBean(CommonSearchService.class);
        ModuleService moduleService = context.getBean(ModuleService.class);
        when(terrakubeClient.searchOrganizationModules(any())).thenAnswer(invocation -> {
            Thread.sleep(300);
            return noVersions();
        });

        ExecutorService executorService = Executors.newFixedThreadPool(CONCURRENT_REQUESTS);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<java.util.concurrent.Future<List<String>>> results = new java.util.ArrayList<>();
        for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
            results.add(executorService.submit(() -> {
                startLatch.await();
                return moduleService.getAvailableVersions("org", "module", "aws");
            }));
        }
        startLatch.countDown();
        for (java.util.concurrent.Future<List<String>> result : results) {
            result.get(10, TimeUnit.SECONDS);
        }
        executorService.shutdown();

        verify(terrakubeClient, times(1)).searchOrganizationModules(any());
        verify(commonSearchService, never()).getOrganizationId(anyString());
    }

    // The single-version lookup behind isVersionRemoved and getModuleArchive is filled by hand, so it must carry the
    // same per-module generation the annotated caches use. A lookup that began before a removal, and so still sees the
    // version active, must not leave that stale row where the next lookup reads it.
    @Test
    void aLateVersionLookupCannotReportARemovedVersionAsAvailable() throws Exception {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        TerrakubeClient api = context.getBean(TerrakubeClient.class);
        ModuleService modules = context.getBean(ModuleService.class);
        RegistryModuleClient registry = context.getBean(RegistryModuleClient.class);
        RegistryCacheKeys keys = context.getBean(RegistryCacheKeys.class);
        RegistryChangeClient changes = mock(RegistryChangeClient.class);
        RegistryChangePoller poller = new RegistryChangePoller(changes, keys);

        UUID cursor = UUID.randomUUID();
        when(changes.changes(null)).thenReturn(new RegistryChangeClient.Page(cursor, true, List.of()));
        when(changes.changes(cursor)).thenReturn(new RegistryChangeClient.Page(UUID.randomUUID(), false,
                List.of(new RegistryChangeClient.Change("module", "org", "module", "aws"))));

        // A different module activates the change feed before the race.
        when(api.searchOrganizationModules(any())).thenReturn(noVersions());
        modules.getAvailableVersions("org", "other", "aws");
        poller.poll();

        // The first lookup returns the version active, but only after the removal hint has arrived. The second finds it
        // removed.
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(registry.search(any())).thenAnswer(invocation -> {
            started.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return response("org", "module", null, version(ROW, COMMIT, "active"));
        }).thenReturn(response("org", "module", null, version(ROW, COMMIT, "removed")));

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var stale = executor.submit(() -> modules.isVersionRemoved("org", "module", "aws", "1.0.0"));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                poller.poll();
            } finally {
                finish.countDown();
            }
            // The in-flight lookup still saw the version active.
            assertEquals(false, stale.get(10, TimeUnit.SECONDS));
        }

        // The next lookup must not read the active row the late lookup cached: the generation moved, so it resolves
        // afresh and reports the removal.
        assertEquals(true, modules.isVersionRemoved("org", "module", "aws", "1.0.0"));
        verify(registry, times(2)).search(any());
    }
}
