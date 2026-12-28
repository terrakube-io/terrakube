package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.module.Module;
import io.terrakube.client.model.organization.module.ModuleAttributes;
import io.terrakube.client.model.organization.module.Relationships;
import io.terrakube.client.model.organization.module.SshData;
import io.terrakube.client.model.organization.module.version.ModuleVersion;
import io.terrakube.client.model.organization.module.version.ModuleVersionAttributes;
import io.terrakube.client.model.organization.workspace.VcsData;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.ModuleWebServiceImpl;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.local.LocalStorageServiceImpl;
import io.terrakube.registry.service.git.GitServiceImpl;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.search.CommonSearchService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Downloads after the API deleted the archive of a version whose tag moved, with a real repository, clone, local
 * storage and a warm path cache.
 */
class ModuleServiceImplMovedTagTest {

    private static final String DOWNLOAD = "/terraform/modules/v1/org/module/aws/1.0.0/download";

    @TempDir
    Path tempDir;

    private String userHome;
    private Path repository;
    private AnnotationConfigApplicationContext context;
    private TerrakubeClient terrakubeClient;
    private MockMvc mockMvc;

    @Configuration
    @EnableCaching
    static class TestConfig {
        @Bean
        CacheManager cacheManager() {
            return new CacheConfig().cacheManager(new OpenRegistryProperties());
        }

        @Bean
        TerrakubeClient terrakubeClient() {
            return mock(TerrakubeClient.class);
        }

        @Bean
        CommonSearchService commonSearchService() {
            return new CommonSearchService(null) {
                @Override
                public String getOrganizationId(String organizationName) {
                    return "org-id";
                }
            };
        }

        @Bean
        StorageService storageService() {
            return LocalStorageServiceImpl.builder().gitService(new GitServiceImpl(mock(ServerKeyDatabase.class)))
                    .registryHostname("").build();
        }

        @Bean
        ModuleServiceImpl moduleService(TerrakubeClient terrakubeClient, StorageService storageService,
                CommonSearchService commonSearchService, CacheManager cacheManager) {
            return new ModuleServiceImpl(terrakubeClient, storageService, commonSearchService,
                    mock(RegistryVcsClient.class), cacheManager);
        }

        @Bean
        ModuleInspectorService moduleInspectorService(ModuleService moduleService, StorageService storageService) {
            return new ModuleInspectorService(moduleService, storageService);
        }
    }

    @BeforeEach
    void setUp() {
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
        repository = tempDir.resolve("repo");

        context = new AnnotationConfigApplicationContext(TestConfig.class);
        terrakubeClient = context.getBean(TerrakubeClient.class);
        ModuleAuthorizationService authorization = mock(ModuleAuthorizationService.class);
        when(authorization.isAuthorized(any(), any())).thenReturn(true);
        ModuleService moduleService = context.getBean(ModuleService.class);
        // Not part of these tests, and it asks the API.
        context.getBean(CacheManager.class).getCache(CacheConfig.MODULE_VERSION_REMOVED_CACHE)
                .put(new SimpleKey("org", "module", "aws", "1.0.0"), false);
        mockMvc = MockMvcBuilders.standaloneSetup(new ModuleWebServiceImpl(moduleService,
                context.getBean(StorageService.class), null, authorization)).build();

        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource(repository.toUri().toString());
        Relationships relationships = new Relationships();
        relationships.setVcs(new VcsData());
        relationships.setSsh(new SshData());
        Module module = new Module();
        module.setId("module-id");
        module.setAttributes(attributes);
        module.setRelationships(relationships);
        Response<List<Module>> modules = new Response<>();
        modules.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "module", "aws")).thenReturn(modules);
        apiReturnsVersions(true);
    }

    @AfterEach
    void tearDown() {
        context.close();
        System.setProperty("user.home", userHome);
    }

    @Test
    void theNextDownloadAfterTheArchiveWasDeletedGetsTheNewCommit() throws Exception {
        commitAndTag("first");
        assertThat(downloadMainTf()).isEqualTo("first");

        commitAndTag("second");
        deleteArchiveLikeTheApi();

        assertThat(downloadMainTf()).isEqualTo("second");
    }

    @Test
    void aDeletedTagIsNoLongerServedAndItsNewCommitIsOnceItIsCreatedAgain() throws Exception {
        commitAndTag("first");
        assertThat(downloadMainTf()).isEqualTo("first");

        try (Git git = Git.open(repository.toFile())) {
            git.tagDelete().setTags("v1.0.0").call();
        }
        apiReturnsVersions(false);
        deleteArchiveLikeTheApi();
        assertThatThrownBy(this::downloadMainTf).hasStackTraceContaining("1.0.0");

        commitAndTag("second");
        apiReturnsVersions(true);
        assertThat(downloadMainTf()).isEqualTo("second");
    }

    @Test
    void moduleDetailsPackTheVersionAgain() throws Exception {
        commitAndTag("first");
        downloadMainTf();
        commitAndTag("output \"second\" {}");
        deleteArchiveLikeTheApi();

        assertThat(context.getBean(ModuleInspectorService.class).details("org", "module", "aws", "1.0.0", "").outputs())
                .extracting(output -> output.name()).containsExactly("second");
    }

    private void apiReturnsVersions(boolean tagExists) {
        ModuleVersionAttributes attributes = new ModuleVersionAttributes();
        attributes.setVersion("1.0.0");
        attributes.setGitTag("v1.0.0");
        ModuleVersion version = new ModuleVersion();
        version.setAttributes(attributes);
        Response<List<ModuleVersion>> versions = new Response<>();
        versions.setData(tagExists ? List.of(version) : List.of());
        when(terrakubeClient.getAllVersionsByOrganizationIdAndModuleId("org-id", "module-id")).thenReturn(versions);
    }

    private void deleteArchiveLikeTheApi() throws Exception {
        // The path LocalStorageTypeServiceImpl.deleteModuleVersionStorage deletes in the API.
        Files.delete(tempDir.resolve("home/.terraform-spring-boot/local/modules/org/module/aws/1.0.0/module.zip"));
    }

    private void commitAndTag(String content) throws Exception {
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), content);
            git.add().addFilepattern(".").call();
            git.commit().setMessage(content).setSign(false).call();
            git.tagDelete().setTags("v1.0.0").call();
            git.tag().setName("v1.0.0").setAnnotated(false).setSigned(false).call();
        }
    }

    private String downloadMainTf() throws Exception {
        String path = mockMvc.perform(get(DOWNLOAD)).andExpect(status().isNoContent())
                .andExpect(header().exists("X-Terraform-Get")).andReturn().getResponse().getHeader("X-Terraform-Get");
        byte[] zip = mockMvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.getName().equals("main.tf")) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("main.tf is not in the served archive");
    }
}
