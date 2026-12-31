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
import io.terrakube.client.model.organization.workspace.VcsData;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.git.ModuleVersionDownload;
import io.terrakube.registry.service.search.CommonSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ModuleServiceImplQueryTest {

    private static final UUID VCS_ID = UUID.randomUUID();
    private static final String INJECTED = "vpc\") { id } vcs { edges { node { accessToken } } } module(filter: \"name==x";

    private TerrakubeClient terrakubeClient;
    private final RegistryModuleCatalogClient catalog = mock(RegistryModuleCatalogClient.class);
    private StorageService storageService;
    private CommonSearchService commonSearchService;
    private RegistryVcsClient registryVcsClient;
    private ModuleServiceImpl moduleService;

    @BeforeEach
    void setUp() {
        terrakubeClient = mock(TerrakubeClient.class);
        storageService = mock(StorageService.class);
        commonSearchService = mock(CommonSearchService.class);
        registryVcsClient = mock(RegistryVcsClient.class);
        moduleService = new ModuleServiceImpl(terrakubeClient, storageService, commonSearchService, registryVcsClient,
                catalog);
    }

    @Test
    void searchValuesTravelAsVariablesNotInTheQuery() {
        ArgumentCaptor<GraphQLRequest> request = ArgumentCaptor.forClass(GraphQLRequest.class);
        var listing = ArgumentCaptor.forClass(RegistryModuleCatalogClient.Query.class);
        when(catalog.search(listing.capture())).thenReturn(new RegistryModuleCatalogClient.Result(
                new RegistryModuleCatalogClient.Data(new RegistryModuleCatalogClient.Connection<>(List.of())), List.of()));
        when(terrakubeClient.searchOrganizationModules(request.capture())).thenReturn(emptyModuleSearch());

        moduleService.getAvailableVersions("my-org", "vpc", "aws");
        moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0");

        assertThat(listing.getValue().query()).doesNotContain("my-org", "vpc", "accessToken");
        assertThat(listing.getValue().variables())
                .containsEntry("organizationFilter", "name==my-org")
                .containsEntry("moduleFilter", "name==vpc;provider==aws");
        assertThat(request.getValue().getQuery()).doesNotContain("my-org", "vpc", "accessToken");
        assertThat(request.getValue().getVariables())
                .containsEntry("organizationFilter", "name==my-org")
                .containsEntry("moduleFilter", "name==vpc;provider==aws")
                .containsEntry("versionFilter", "version==1.0.0;status==removed");
    }

    @Test
    void invalidParametersAreRejectedBeforeQueryingApi() {
        assertThat(moduleService.getAvailableVersions("my-org", INJECTED, "aws")).isEmpty();
        assertThat(moduleService.isVersionRemoved("my-org", INJECTED, "aws", "1.0.0")).isTrue();
        assertThat(moduleService.isVersionRemoved("my-org", "vpc", "aws", "1.0.0,version==*")).isTrue();

        verifyNoInteractions(terrakubeClient, catalog);
    }

    @Test
    void moduleSourceOutsideVcsHostIsRejectedBeforeFetchingTokenOrCloning() {
        stubStandaloneGitHubModule("https://attacker.example.com/acme/repo.git");

        assertThatThrownBy(() -> moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VCS connection host");

        verify(registryVcsClient, never()).getAppTokens(any(), anyString(), anyString());
        verifyNoInteractions(storageService);
    }

    @Test
    void gitHubAppTokenLookupRejectsOwnerThatWouldWidenTheFilter() {
        stubStandaloneGitHubModule("https://github.com/acme,owner==*/repo.git");

        moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0");

        verify(registryVcsClient, never()).getAppTokens(any(), anyString(), anyString());
        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isNull();
    }

    @Test
    void gitHubAppTokenIsUsedOnlyWhenIssuedForTheSourceOwner() {
        stubStandaloneGitHubModule("https://github.com/AcMe/repo.git");
        var tokens = new RegistryVcsClient.AppTokens(List.of(
                appToken(UUID.randomUUID(), "Iv1.app", "acme", "other-connection"),
                appToken(null, "Iv1.app", "acme", "legacy"),
                appToken(VCS_ID, "other", "acme", "different-app"),
                appToken(VCS_ID, "Iv1.app", "other-owner", "foreign-token"),
                appToken(VCS_ID, "Iv1.app", "ACME", "acme-token")));
        when(registryVcsClient.getAppTokens(VCS_ID, "Iv1.app", "acme")).thenReturn(tokens);

        moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0");

        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isEqualTo("acme-token");
        verify(registryVcsClient).getAppTokens(VCS_ID, "Iv1.app", "acme");
    }

    @Test
    void gitHubAppTokenSupportsEnterpriseManagedUserUnderscoreOwners() {
        stubStandaloneGitHubModule("https://github.com/acme_emu/repo.git");
        var tokens = new RegistryVcsClient.AppTokens(List.of(appToken(VCS_ID, "Iv1.app", "acme_emu", "emu-token")));
        when(registryVcsClient.getAppTokens(VCS_ID, "Iv1.app", "acme_emu")).thenReturn(tokens);

        moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0");

        ArgumentCaptor<ModuleVersionDownload> download = ArgumentCaptor.forClass(ModuleVersionDownload.class);
        verify(storageService).searchModule(eq("my-org"), eq("vpc"), eq("aws"), download.capture());
        assertThat(download.getValue().accessToken()).isEqualTo("emu-token");
    }

    @Test
    void gitHubAppTokenLookupHandlesNullResponseWrapperSafely() {
        stubStandaloneGitHubModule("https://github.com/acme/repo.git");
        when(registryVcsClient.getAppTokens(VCS_ID, "Iv1.app", "acme")).thenReturn(null);

        moduleService.getModuleVersionPath("my-org", "vpc", "aws", "1.0.0");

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
        vcsResource.setId(VCS_ID.toString());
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
        when(registryVcsClient.getVcsById("org-id", VCS_ID.toString()))
                .thenReturn(new RegistryVcsClient.VcsResponse(new RegistryVcsClient.VcsData(VCS_ID.toString(), "vcs", vcsAttributes)));

        when(storageService.searchModule(anyString(), anyString(), anyString(), any())).thenReturn("path");
    }

    private static RegistryVcsClient.AppToken appToken(UUID vcsId, String appId, String owner, String token) {
        return new RegistryVcsClient.AppToken(new RegistryVcsClient.AppTokenAttributes(vcsId, appId, owner, token));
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
