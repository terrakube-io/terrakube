package io.terrakube.registry.controller;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.response.Response;
import io.terrakube.common.storage.ModulePreviewObject;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.ReadMeServiceImpl;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.service.module.ModulePreviewDownloads;
import io.terrakube.registry.service.module.ModuleService;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.*;
import io.terrakube.registry.service.search.CommonSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ModulePreviewProtocolTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final UUID RELEASE = UUID.randomUUID();
    private static final String ISSUER = "https://identity.example.org";
    private static final String VERSION = "1.5.0-preview.pr42.gaaaaaaaaaaaa";
    private static final String COMMIT = "a".repeat(40);
    private static final String HOST = "https://registry.example.org:8443";
    private final RegistryModuleCatalogClient catalog = mock(RegistryModuleCatalogClient.class);
    private final TerrakubeClient api = mock(TerrakubeClient.class);
    private final ModuleService modules = mock(ModuleService.class);
    private final StorageService storage = mock(StorageService.class);
    private final ModuleDownloadTicketService tickets = new ModuleDownloadTicketService(
            "a2V5LWZvci1pc29sYXRlZC10ZXN0cy1vbmx5", 300);
    private final JwtAuthenticationToken owner = user("managers");
    private ModuleWebServiceImpl controller;
    private ReadMeWebServiceImpl readme;
    private byte[] zip;
    private String digest;
    private String key;

    @BeforeEach
    void setup() throws Exception {
        try (var stream = new ByteArrayOutputStream(); var out = new ZipOutputStream(stream)) {
            out.putNextEntry(new ZipEntry("README.md"));
            out.write("Archived README".getBytes(UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("main.tf"));
            out.write("variable \"network\" {}".getBytes(UTF_8));
            out.closeEntry();
            out.finish();
            zip = stream.toByteArray();
        }
        digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zip));
        key = ModulePreviewObject.key(OWNER, MODULE, digest);
        when(storage.readObject(key)).thenAnswer(call -> Optional.of(new ByteArrayInputStream(zip)));
        serve(new Release(RELEASE, VERSION, "active", null, COMMIT, "feature/network", digest));
        membership(OWNER, "managers");
        replica();
    }

    private void replica() {
        var search = mock(CommonSearchService.class);
        when(search.getOrganizationId("publisher")).thenReturn(OWNER.toString());
        var authorization = new ModuleAuthorizationService(search, api, ISSUER, "owners", "DEX");
        var properties = new OpenRegistryProperties();
        properties.setHostname(HOST);
        properties.setDirectStorageDownload(true);
        var previews = new ModulePreviewDownloads(catalog, authorization, tickets, properties, storage);
        controller = new ModuleWebServiceImpl(modules, storage, tickets, authorization, mock(ModuleInspectorService.class));
        controller.previews = previews;
        controller.openRegistryProperties = properties;
        readme = new ReadMeWebServiceImpl(modules, mock(ReadMeServiceImpl.class), storage, authorization);
        readme.previews = previews;
    }

    @Test
    void installFromAnotherReplicaKeepsTheDigestAndNeverUsesTheNormalTagOrBucketUrl() {
        String ticket = ticket();
        replica();
        assertThat(tickets.validateTicket(ticket, "publisher", "network", "aws", VERSION)).isFalse();
        var response = controller.getModuleZip("publisher", "network", "aws", VERSION,
                ticket, null, new MockHttpServletRequest());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat((byte[]) response.getBody()).isEqualTo(zip);
        verify(storage).readObject(key);
        verifyNoMoreInteractions(storage);
        verify(modules).updateModuleDownloadCount("publisher", "network", "aws");
        verifyNoMoreInteractions(modules);
    }

    @Test
    void detailsReadmeAndDirectDownloadsResolveTheSameArchive() {
        var details = controller.getModuleDetails("publisher", "network", "aws", VERSION, "", owner);
        assertThat(details.getBody().readme()).isEqualTo("Archived README");
        assertThat(details.getBody().variables()).hasSize(1);
        assertThat(readme.getModuleVersionPath("publisher", "network", "aws", VERSION, owner)
                .getBody().getContent()).isEqualTo("Archived README");
        assertThat((byte[]) controller.getModuleZip("publisher", "network", "aws", VERSION, null, owner,
                new MockHttpServletRequest()).getBody()).isEqualTo(zip);
        verify(storage, times(3)).readObject(key);
        verifyNoMoreInteractions(storage);
        verifyNoInteractions(modules);
    }

    @Test
    void uniquePreviewShapedTagsStillUseThePublishedTag() {
        serve(new Release(RELEASE, VERSION, "active", "v" + VERSION, COMMIT, null, null));
        when(modules.getModuleVersionPath("publisher", "network", "aws", VERSION)).thenReturn(HOST + "/tag");
        var response = controller.getModuleVersionPath("publisher", "network", "aws", VERSION, owner);
        assertThat(response.getHeaders().getFirst("X-Terraform-Get")).startsWith(HOST + "/tag?ticket=");
        verify(storage, never()).readObject(any());
    }

    @Test
    void stableVersionsNeverPayForAPreviewLookup() {
        when(modules.getModuleVersionPath("publisher", "network", "aws", "1.0.0")).thenReturn(HOST + "/tag");
        assertThat(controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner)
                .getStatusCode().value()).isEqualTo(204);
        verifyNoInteractions(catalog);
    }

    @Test
    void otherOrMissingCallerCannotReadTheOwnersArchive() {
        var other = user("other");
        assertThat(controller.getModuleVersionPath("publisher", "network", "aws", VERSION, other)
                .getStatusCode().value()).isEqualTo(403);
        assertThat(controller.getModuleZip("publisher", "network", "aws", VERSION, null, null,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.getModuleDetails("publisher", "network", "aws", VERSION, "", other)
                .getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(catalog, storage);
    }

    @Test
    void checksMembershipAgainstLiveOwnerEvenWhenTheNameIsCached() {
        ticket();
        membership(OWNER, "other");
        assertThatThrownBy(this::ticket)
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("403");
        verifyNoInteractions(storage);
    }

    @Test
    void rechecksTheReleaseAfterTicketIssue() {
        String ticket = ticket();
        serve(new Release(UUID.randomUUID(), VERSION, "active", null, COMMIT, "feature/network", digest));
        assertThat(download(ticket)).isEqualTo(403);
        serve(new Release(RELEASE, VERSION, "removed", null, COMMIT, "feature/network", digest));
        assertThatThrownBy(() -> download(ticket)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404");
        verifyNoInteractions(storage);
    }

    @Test
    void missingMetadataAndWrongCommitNeverFallBackToGit() {
        serve(new Release(RELEASE, VERSION, "active", null, "b".repeat(40), "feature/network", digest));
        assertThatThrownBy(this::ticket).isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        serve(new Release(RELEASE, VERSION, "active", null, COMMIT, null, digest));
        assertThatThrownBy(this::ticket).isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        when(catalog.search(any())).thenReturn(new Result(null, List.of("incomplete")));
        assertThatThrownBy(this::ticket).isInstanceOf(StorageUnavailableException.class);
        verifyNoInteractions(storage, modules);
    }

    @Test
    void wrongTicketPurposeAndWrongPathNeverReadStoredObjects() {
        String ticket = ticket();
        assertThat(controller.getModuleZip("publisher", "other", "aws", VERSION, ticket, null,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        assertThat(download(tickets.generateTicket("publisher", "network", "aws", VERSION))).isEqualTo(403);
        assertThat(download(ticket.replace("preview.", "shared."))).isEqualTo(403);
        verifyNoInteractions(storage);
    }

    @Test
    void missingOrDamagedContentIsNeverServed() {
        String ticket = ticket();
        when(storage.readObject(key)).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new ByteArrayInputStream("different".getBytes(UTF_8))));
        assertThatThrownBy(() -> download(ticket)).isInstanceOf(StorageUnavailableException.class);
        assertThatThrownBy(() -> download(ticket)).isInstanceOf(StorageUnavailableException.class);
        verify(storage, times(2)).readObject(key);
        verifyNoMoreInteractions(storage);
    }

    private String ticket() {
        var response = controller.getModuleVersionPath("publisher", "network", "aws", VERSION, owner);
        assertThat(response.getStatusCode().value()).isEqualTo(204);
        String location = response.getHeaders().getFirst("X-Terraform-Get");
        assertThat(location).startsWith(HOST + "/terraform/modules/v1/download/publisher/network/aws/"
                + VERSION + "/module.zip?ticket=preview.").doesNotContain(OWNER.toString(), MODULE.toString());
        return location.substring(location.indexOf("?ticket=") + 8);
    }

    private int download(String ticket) {
        return controller.getModuleZip("publisher", "network", "aws", VERSION, ticket, null,
                new MockHttpServletRequest()).getStatusCode().value();
    }

    private void serve(Release version) {
        var module = new PublishedModule(MODULE, "network", "aws", null, null, null, edges(version));
        var publisher = new Publisher(OWNER, "publisher", edges(module));
        when(catalog.search(any())).thenReturn(new Result(new Data(edges(publisher)), null));
    }

    private static <T> Connection<T> edges(T node) {
        return new Connection<>(List.of(new Edge<>(node)));
    }

    private void membership(UUID orgId, String name) {
        Team team = mock(Team.class, RETURNS_DEEP_STUBS);
        when(team.getAttributes().getName()).thenReturn(name);
        Response<List<Team>> response = new Response<>();
        response.setData(List.of(team));
        doReturn(response).when(api).getAllTeams(orgId.toString());
    }

    private static JwtAuthenticationToken user(String group) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("test")
                .header("alg", "HS256").claim("iss", ISSUER).claim("groups", List.of(group)).build(), List.of());
    }
}
