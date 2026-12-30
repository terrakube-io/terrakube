package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.generic.Resource;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.module.OrganizationConnection;
import io.terrakube.client.model.graphql.queries.search.module.SearchOrganizationModuleResponse;
import io.terrakube.client.model.organization.module.Module;
import io.terrakube.client.model.organization.module.ModuleAttributes;
import io.terrakube.client.model.organization.module.Relationships;
import io.terrakube.client.model.organization.module.SshData;
import io.terrakube.client.model.organization.vcs.github_app_token.GitHubAppToken;
import io.terrakube.client.model.organization.vcs.github_app_token.GitHubAppTokenAttributes;
import io.terrakube.client.model.organization.workspace.VcsData;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.git.ModuleVersionDownload;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.search.CommonSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static io.terrakube.registry.service.module.ModuleVersionResponses.COMMIT;
import static io.terrakube.registry.service.module.ModuleVersionResponses.ROW;
import static io.terrakube.registry.service.module.ModuleVersionResponses.response;
import static io.terrakube.registry.service.module.ModuleVersionResponses.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ModuleServiceImplQueryTest {

    private static final String INJECTED = "vpc\") { id } vcs { edges { node { accessToken } } } module(filter: \"name==x";

    private TerrakubeClient terrakubeClient;
    private StorageService storageService;
    private CommonSearchService commonSearchService;
    private RegistryVcsClient registryVcsClient;
    private RegistryModuleClient registryModuleClient;
    private ModuleServiceImpl moduleService;

    @BeforeEach
    void setUp() {
        terrakubeClient = mock(TerrakubeClient.class);
        storageService = mock(StorageService.class);
        commonSearchService = mock(CommonSearchService.class);
        registryModuleClient = mock(RegistryModuleClient.class);
        registryVcsClient = mock(RegistryVcsClient.class);
        moduleService = new ModuleServiceImpl(terrakubeClient, storageService, commonSearchService, registryVcsClient,
                registryModuleClient, new CacheConfig().cacheManager(new OpenRegistryProperties()), new RegistryCacheKeys());
        when(registryModuleClient.search(any())).thenReturn(response("my-org", "vpc", null, version(ROW, COMMIT, "active")));
    }

    @Test
    void searchValuesTravelAsVariablesNotInTheQuery() {
        ArgumentCaptor<GraphQLRequest> versions = ArgumentCaptor.forClass(GraphQLRequest.class);
        ArgumentCaptor<RegistryModuleClient.Query> version = ArgumentCaptor.forClass(RegistryModuleClient.Query.class);
        when(terrakubeClient.searchOrganizationModules(versions.capture())).thenReturn(emptyModuleSearch());

        moduleService.getAvailableVersions("my-org", "vpc", "aws");
        moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0");

        verify(registryModuleClient).search(version.capture());
        assertThat(List.of(versions.getValue().getQuery(), version.getValue().query())).allSatisfy(query ->
                assertThat(query).doesNotContain("my-org").doesNotContain("vpc").doesNotContain("accessToken"));
        assertThat(List.of(versions.getValue().getVariables(), version.getValue().variables())).allSatisfy(variables -> {
            assertThat(variables.get("organizationFilter")).isEqualTo("name==my-org");
            assertThat(variables.get("moduleFilter")).isEqualTo("name==vpc;provider==aws");
        });
        assertThat(version.getValue().variables()).containsEntry("versionFilter", "version==1.0.0");
    }

    @Test
    void removedAndMissingVersionsAreRefusedAndOnlyAMissingOneIsAskedForAgain() {
        when(registryModuleClient.search(any())).thenReturn(response("my-org", "vpc", null));
        assertThat(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0")).isTrue();
        assertThatThrownBy(() -> moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));

        // Just published: this replica must not remember that it was missing.
        when(registryModuleClient.search(any())).thenReturn(response("my-org", "vpc", null, version(ROW, COMMIT, "deprecated")));
        assertThat(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0")).isFalse();

        when(registryModuleClient.search(any())).thenReturn(response("my-org", "vpc", null, version(ROW, COMMIT, "removed")));
        assertThat(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0")).isFalse();
        verify(registryModuleClient, times(3)).search(any());
        assertThat(moduleService.isVersionRemoved("my-org", "other", "aws", "1.0.0")).isTrue();
        verifyNoInteractions(storageService);
    }

    @Test
    void invalidParametersAreRejectedBeforeQueryingApi() {
        assertThat(moduleService.getAvailableVersions("my-org", INJECTED, "aws")).isEmpty();
        assertThat(moduleService.isVersionRemoved("my-org", INJECTED, "aws", "1.0.0")).isTrue();
        assertThat(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0,version==*")).isTrue();

        verifyNoInteractions(terrakubeClient, registryModuleClient);
    }

    @Test
    void moduleSourceOutsideVcsHostIsRejectedBeforeFetchingTokenOrCloning() {
        stubStandaloneGitHubModule("https://attacker.example.com/acme/repo.git");

        assertThatThrownBy(() -> moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VCS connection host");

        verify(terrakubeClient, never()).getGitHubAppTokenByVcsIdAndOwner(anyString(), anyString());
        verifyNoInteractions(storageService);
    }

    @Test
    void gitHubAppTokenLookupRejectsOwnerThatWouldWidenTheFilter() {
        stubStandaloneGitHubModule("https://github.com/acme,owner==*/repo.git");

        moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0");

        verify(terrakubeClient, never()).getGitHubAppTokenByVcsIdAndOwner(anyString(), anyString());
        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isNull();
    }

    @Test
    void gitHubAppTokenIsUsedOnlyWhenIssuedForTheSourceOwner() {
        stubStandaloneGitHubModule("https://github.com/acme/repo.git");
        Response<List<GitHubAppToken>> tokens = new Response<>();
        tokens.setData(List.of(appToken("other-owner", "foreign-token"), appToken("ACME", "acme-token")));
        when(terrakubeClient.getGitHubAppTokenByVcsIdAndOwner("acme", "Iv1.app")).thenReturn(tokens);

        moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0");

        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isEqualTo("acme-token");
    }

    @Test
    void gitHubAppTokenSupportsEnterpriseManagedUserUnderscoreOwners() {
        stubStandaloneGitHubModule("https://github.com/acme_emu/repo.git");
        Response<List<GitHubAppToken>> tokens = new Response<>();
        tokens.setData(List.of(appToken("acme_emu", "emu-token")));
        when(terrakubeClient.getGitHubAppTokenByVcsIdAndOwner("acme_emu", "Iv1.app")).thenReturn(tokens);

        moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0");

        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isEqualTo("emu-token");
    }

    @Test
    void gitHubAppTokenLookupHandlesNullResponseWrapperSafely() {
        stubStandaloneGitHubModule("https://github.com/acme/repo.git");
        when(terrakubeClient.getGitHubAppTokenByVcsIdAndOwner("acme", "Iv1.app")).thenReturn(null);

        moduleService.getModuleArchive("my-org", "vpc", "aws", "1.0.0");

        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isNull();
    }

    private void stubStandaloneGitHubModule(String source) {
        when(commonSearchService.getOrganizationId("my-org")).thenReturn("org-id");

        Module module = new Module();
        module.setId("module-id");
        ModuleAttributes attributes = new ModuleAttributes();
        attributes.setSource(source);
        module.setAttributes(attributes);
        Relationships relationships = new Relationships();
        VcsData vcsData = new VcsData();
        Resource vcsResource = new Resource();
        vcsResource.setId("vcs-id");
        vcsResource.setType("vcs");
        vcsData.setData(vcsResource);
        relationships.setVcs(vcsData);
        relationships.setSsh(new SshData());
        module.setRelationships(relationships);
        Response<List<Module>> moduleResponse = new Response<>();
        moduleResponse.setData(List.of(module));
        when(terrakubeClient.getModuleByNameAndProvider("org-id", "vpc", "aws")).thenReturn(moduleResponse);

        RegistryVcsClient.VcsAttributes vcsAttributes = new RegistryVcsClient.VcsAttributes(
                "github-app", null, "Iv1.app", null, "GITHUB", "STANDALONE",
                "https://github.com", "https://api.github.com");
        when(registryVcsClient.getVcsById("org-id", "vcs-id"))
                .thenReturn(new RegistryVcsClient.VcsResponse(new RegistryVcsClient.VcsData("vcs-id", "vcs", vcsAttributes)));

        when(storageService.searchModule(anyString(), anyString(), anyString(), any())).thenReturn("path");
    }

    private static GitHubAppToken appToken(String owner, String token) {
        GitHubAppTokenAttributes attributes = new GitHubAppTokenAttributes();
        attributes.setOwner(owner);
        attributes.setToken(token);
        GitHubAppToken gitHubAppToken = new GitHubAppToken();
        gitHubAppToken.setAttributes(attributes);
        return gitHubAppToken;
    }

    private static GraphQLResponse<SearchOrganizationModuleResponse> emptyModuleSearch() {
        OrganizationConnection organizations = new OrganizationConnection();
        organizations.setEdges(List.of());
        SearchOrganizationModuleResponse data = new SearchOrganizationModuleResponse();
        data.setOrganization(organizations);
        GraphQLResponse<SearchOrganizationModuleResponse> response = new GraphQLResponse<>();
        response.setData(data);
        return response;
    }
}
