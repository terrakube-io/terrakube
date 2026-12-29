package io.terrakube.registry.controller;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.ReadMeServiceImpl;
import io.terrakube.registry.service.git.GitService;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.module.ModuleArchiveHistory;
import io.terrakube.registry.service.module.ModuleAuthorizationService;
import io.terrakube.registry.service.module.ModuleDownloadTicketService;
import io.terrakube.registry.service.module.ModuleService;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.*;
import io.terrakube.registry.service.module.SharedModuleAccess;
import io.terrakube.registry.service.module.SharedModuleDownloads;
import io.terrakube.registry.service.search.CommonSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class SharedModuleProtocolTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID CONSUMER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final Grant GRANT = new Grant(UUID.randomUUID(), CONSUMER);
    private static final Release STABLE = release("1.0.0", "active");
    private static final String ISSUER = "https://identity.example.org";
    private static final String BASE = "https://example.org/api/private-registry";
    private static final byte[] ZIP = "shared archive".getBytes(StandardCharsets.UTF_8);

    private final RegistryModuleCatalogClient elide = mock(RegistryModuleCatalogClient.class);
    private final ModuleService modules = mock(ModuleService.class);
    private final StorageService storage = mock(StorageService.class);
    private final GitService git = mock(GitService.class);
    private final ModuleInspectorService inspector = mock(ModuleInspectorService.class);
    private final ReadMeServiceImpl readme = mock(ReadMeServiceImpl.class);
    private static final String TEST_KEY = "a2V5LWZvci1pc29sYXRlZC10ZXN0cy1vbmx5";
    private ModuleDownloadTicketService tickets;
    private final JwtAuthenticationToken consumer = user("consumer-team");
    private ModuleWebServiceImpl controller;
    private ReadMeWebServiceImpl readmeController;

    @BeforeEach
    void configureRegistry() {
        newReplica();
        when(storage.objectExists(startsWith("shared-modules/"))).thenReturn(true);
        when(storage.readObject(startsWith("shared-modules/")))
                .thenAnswer(call -> Optional.of(new ByteArrayInputStream(ZIP)));
        serve(List.of(GRANT), STABLE);
    }

    private void newReplica() {
        tickets = new ModuleDownloadTicketService(TEST_KEY, 300);
        var api = mock(TerrakubeClient.class);
        var search = mock(CommonSearchService.class);
        when(search.getOrganizationId("publisher")).thenReturn(OWNER.toString());
        doReturn(teams("source-team")).when(api).getAllTeams(OWNER.toString());
        doReturn(teams("consumer-team")).when(api).getAllTeams(CONSUMER.toString());
        var authorization = new ModuleAuthorizationService(search, api, ISSUER, "owner", "DEX");
        var properties = new OpenRegistryProperties();
        properties.setHostname(BASE);
        properties.setDirectStorageDownload(true);
        var history = new ModuleArchiveHistory(storage);
        var access = new SharedModuleAccess(elide, authorization, history);
        var downloads = new SharedModuleDownloads(access, tickets, properties, modules, git, storage, history);
        controller = new ModuleWebServiceImpl(modules, storage, tickets, authorization, inspector);
        controller.sharedModules = downloads;
        controller.openRegistryProperties = properties;
        readmeController = new ReadMeWebServiceImpl(modules, readme, storage, authorization);
        readmeController.sharedModules = downloads;
    }

    @Test
    void sameOrganizationReadsAreUnchangedAndDoNotConsultGrants() {
        when(modules.getAvailableVersions("publisher", "network", "aws")).thenReturn(List.of("2.0.0-rc.1"));
        var response = controller.searchModuleVersions("publisher", "network", "aws", user("source-team"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verifyNoInteractions(elide);
    }

    @Test
    void anUnconfirmedSharedTagNeverFallsBackToTheOldNameBasedArchive() {
        var owner = user("source-team");
        when(elide.search(any())).thenReturn(new Result(catalog(List.of(GRANT), STABLE), List.of("partial")));
        assertThatThrownBy(() -> controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner))
                .isInstanceOf(StorageUnavailableException.class);
        serve(List.of(GRANT), new Release(STABLE.id(), "1.0.0", "active", STABLE.gitTag(), null, null, null));
        assertThat(controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner)
                .getStatusCode().value()).isEqualTo(404);
        serve(List.of(GRANT));
        assertThat(controller.getModuleZip("publisher", "network", "aws", "1.0.0", null, owner,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(404);
        verify(modules, never()).getModuleVersionPath(any(), any(), any(), any());
        verifyNoInteractions(storage);
    }

    @Test
    void onlyOwnerDownloadsMayUseAPresignedObject() {
        when(storage.presignObject(startsWith("shared-modules/")))
                .thenAnswer(c -> Optional.of(URI.create("https://store.example.org/" + c.getArgument(0))));
        var owner = user("source-team");
        var first = controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner);
        String url = first.getHeaders().getFirst("X-Terraform-Get");
        assertThat(url).startsWith("https://store.example.org/shared-modules/").endsWith("/module.zip");
        var redirected = controller.getModuleZip("publisher", "network", "aws", "1.0.0", null, owner,
                new MockHttpServletRequest());
        assertThat(redirected.getHeaders().getLocation()).isEqualTo(URI.create(url));
        assertThat(download(requestTicket())).isEqualTo(200);
        String key = URI.create(url).getPath().substring(1);
        verify(storage, times(2)).presignObject(key);
        verify(storage).readObject(key);
        verify(storage).objectExists(key);
        verify(storage, never()).getPresignedDownloadUrl(any(), any(), any(), any());

        serve(List.of(GRANT), new Release(STABLE.id(), STABLE.version(), "deprecated",
                STABLE.gitTag(), "b".repeat(40), null, null));
        var next = controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner);
        assertThat(next.getHeaders().getFirst("X-Terraform-Get"))
                .startsWith("https://store.example.org/shared-modules/").isNotEqualTo(url);
    }

    @Test
    void aGrantChangeReusesTheObjectWithoutReauthorizingTheFirstTicket() {
        String ticket = requestTicket();
        serve(List.of(new Grant(UUID.randomUUID(), CONSUMER)), STABLE);
        assertThat(download(ticket)).isEqualTo(403);
        String replacement = requestTicket();
        assertThat(replacement).isNotEqualTo(ticket);
        assertThat(download(replacement)).isEqualTo(200);
        verify(storage).objectExists(startsWith("shared-modules/"));
        verify(storage).readObject(any());
    }

    @Test
    void movingTheFolderRekeysTheSameGitObject() {
        String first = requestTicket();
        var module = new PublishedModule(MODULE, "network", "aws", "net/", "other-module",
                edges(List.of(GRANT)), edges(List.of(STABLE)));
        when(elide.search(any())).thenReturn(new Result(
                new Data(edges(List.of(new Publisher(OWNER, "publisher", edges(List.of(module)))))), List.of()));
        assertThat(download(first)).isEqualTo(403);
        assertThat(download(requestTicket())).isEqualTo(200);
        verify(storage, times(2)).objectExists(startsWith("shared-modules/"));
    }

    @Test
    void ownerTicketRequiresTheOriginalIdentityAndNeverBecomesASharedTicket() {
        var owner = user("source-team");
        var path = controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner);
        String url = path.getHeaders().getFirst("X-Terraform-Get");
        String ticket = url.substring(url.indexOf("?ticket=") + 8);
        assertThat(ticket).startsWith("tag.");
        clearInvocations(elide);
        assertThat(download(ticket.replace("tag.", "shared."))).isEqualTo(403);
        assertThat(controller.getModuleZip("publisher", "network", "google", "1.0.0", ticket, null,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(elide);

        assertThat(download(ticket)).isEqualTo(200);
        serve(List.of(GRANT), release("1.0.0", "active"));
        assertThat(download(ticket)).isEqualTo(403);
        serve(List.of(GRANT), release("1.0.0", "removed"));
        assertThat(controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", owner)
                .getStatusCode().value()).isEqualTo(404);
        verify(storage, never()).downloadModule(any(), any(), any(), any());
    }

    @Test
    void consumerSeesOnlyStableTaggedVersionsOfTheNamedModule() {
        serve(List.of(GRANT), STABLE, release("1.1.0", "deprecated"), release("1.2.0", "removed"),
                release("2.0.0-rc.1", "active"), release("2.0.0-preview.pr1.g777", "active"),
                release("1.0.1", null), release("branch", "active"), release("1.9.0+ci.007.eu-west", "active"),
                new Release(UUID.randomUUID(), "1.3.0", "active", "wrong/v1.3.0", STABLE.commit(), null, null),
                new Release(UUID.randomUUID(), "1.4.0", "active", "net/v1.4.0", null, null, null));
        var response = controller.searchModuleVersions("publisher", "network", "aws", consumer);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().getModules().getFirst().getVersions())
                .extracting(v -> v.getVersion()).containsExactly("1.0.0", "1.1.0", "1.9.0+ci.007.eu-west");
        assertThat(controller.searchModuleVersions("publisher", "other", "aws", consumer).getStatusCode().value())
                .isEqualTo(403);
        assertThat(controller.searchModuleVersions("publisher", "network", "gcp", consumer).getStatusCode().value())
                .isEqualTo(403);
        assertThat(controller.searchModuleVersions("publisher", "network", "aws", user("other")).getStatusCode().value())
                .isEqualTo(403);
        verifyNoInteractions(modules, storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.0.0-preview.1", "1.0.0-rc.1", "not-a-version", "1.2", "01.0.0",
            "1.0.0+", "1.0.0+.ci", "1.0.0+x..y", "1.0.0+ci.", "1.0.0+a+b", "1.0.0+bad_meta", "1.0.0-rc+build"})
    void previewAndInvalidVersionsAreNeverServedThroughAGrant(String version) {
        var path = controller.getModuleVersionPath("publisher", "network", "aws", version, consumer);
        assertThat(path.getStatusCode().value()).isEqualTo(403);
        assertThat(controller.getModuleDetails("publisher", "network", "aws", version, "", consumer)
                .getStatusCode().value()).isEqualTo(403);
        assertThat(readmeController.getModuleVersionPath("publisher", "network", "aws", version, consumer)
                .getStatusCode().value()).isEqualTo(403);
        assertThat(controller.getModuleZip("publisher", "network", "aws", version, null, consumer,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(elide, modules, git, storage, inspector, readme);
    }

    @Test
    void aSharedTicketIsRecheckedOnEveryReplicaAndNeverRedirectsToStorage() {
        String ticket = requestTicket();
        assertThat(tickets.validateTicket(ticket, "publisher", "network", "aws", "1.0.0")).isFalse();
        newReplica();
        assertThat(download(ticket)).isEqualTo(200);
        assertThat(controller.getModuleZip("publisher", "other", "aws", "1.0.0", ticket, null,
                new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        serve(List.of(), STABLE);
        assertThat(download(ticket)).isEqualTo(403);
        serve(List.of(new Grant(UUID.randomUUID(), CONSUMER)), STABLE);
        assertThat(download(ticket)).isEqualTo(403);
        verify(storage).readObject(startsWith("shared-modules/"));
        verify(storage, never()).getPresignedDownloadUrl(anyString(), anyString(), anyString(), anyString());
        verify(storage, never()).downloadModule(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRemovedOrReplacedReleaseInvalidatesTheOutstandingTicket() {
        String ticket = requestTicket();
        serve(List.of(GRANT), new Release(STABLE.id(), "1.0.0", "removed", STABLE.gitTag(), STABLE.commit(), null, null));
        assertThat(download(ticket)).isEqualTo(403);
        serve(List.of(GRANT), new Release(STABLE.id(), "1.0.0", "active", STABLE.gitTag(), "b".repeat(40), null, null));
        assertThat(download(ticket)).isEqualTo(403);
        serve(List.of(GRANT), release("1.0.0", "active"));
        assertThat(download(ticket)).isEqualTo(403);
        verify(storage, never()).readObject(any());
    }

    @Test
    void missingEvidenceAndPartialGraphqlResponsesFailClosed() {
        String ticket = requestTicket();
        when(elide.search(any())).thenReturn(new Result(catalog(List.of(GRANT), STABLE), List.of("incomplete")))
                .thenThrow(new IllegalStateException("API unavailable"));
        assertThat(download(ticket)).isEqualTo(403);
        assertThat(controller.searchModuleVersions("publisher", "network", "aws", consumer)
                .getStatusCode().value()).isEqualTo(403);
        verify(storage, never()).readObject(any());
    }

    @Test
    void missingIdentityOrMalformedTicketDoesNoGrantLookup() {
        assertThat(download("shared.invalid")).isEqualTo(403);
        assertThat(controller.searchModuleVersions("publisher", "network", "aws", null)
                .getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(elide, storage);
    }

    @Test
    void aFailedCheckoutHasNoTicketAndDoesNotPoisonTheNextAttempt() {
        when(storage.objectExists(any())).thenReturn(false);
        when(modules.sharedSource(any())).thenThrow(new IllegalStateException("sensitive upstream response"));
        org.assertj.core.api.Assertions.assertThatThrownBy(this::requestTicket)
                .isInstanceOf(io.terrakube.registry.plugin.storage.StorageUnavailableException.class)
                .hasMessageNotContaining("sensitive");
        when(storage.objectExists(any())).thenReturn(true);
        assertThat(download(requestTicket())).isEqualTo(200);
    }

    @Test
    void aRevocationDuringPreparationStopsDirectArchiveAccess() {
        when(storage.objectExists(any())).thenAnswer(call -> {
            serve(List.of(), STABLE);
            return true;
        });
        var response = controller.getModuleZip("publisher", "network", "aws", "1.0.0", null, consumer,
                new MockHttpServletRequest());
        assertThat(response.getStatusCode().value()).isEqualTo(403);
        verify(storage, never()).readObject(any());
    }

    private String requestTicket() {
        var response = controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", consumer);
        assertThat(response.getStatusCode().value()).isEqualTo(204);
        String location = response.getHeaders().getFirst("X-Terraform-Get");
        assertThat(location).startsWith(BASE + "/terraform/modules/v1/download/publisher/network/aws/1.0.0/module.zip?ticket=shared.")
                .doesNotContain(CONSUMER.toString(), GRANT.id().toString());
        return location.substring(location.indexOf("?ticket=") + 8);
    }

    private int download(String ticket) {
        var response = controller.getModuleZip("publisher", "network", "aws", "1.0.0", ticket, null,
                new MockHttpServletRequest());
        if (response.getStatusCode().value() == 200) {
            assertThat(response.getBody()).isInstanceOf(InputStreamResource.class);
            try (var stream = ((InputStreamResource) response.getBody()).getInputStream()) {
                assertThat(stream.readAllBytes()).isEqualTo(ZIP);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        }
        return response.getStatusCode().value();
    }

    private void serve(List<Grant> grants, Release... versions) {
        when(elide.search(any())).thenReturn(new Result(catalog(grants, versions), List.of()));
    }

    private static Data catalog(List<Grant> grants, Release... versions) {
        var module = new PublishedModule(MODULE, "network", "aws", "net/", null, edges(grants), edges(List.of(versions)));
        return new Data(edges(List.of(new Publisher(OWNER, "publisher", edges(List.of(module))))));
    }

    private static <T> Connection<T> edges(List<T> rows) {
        return new Connection<>(rows.stream().map(Edge::new).toList());
    }

    private static Release release(String version, String status) {
        return new Release(UUID.randomUUID(), version, status, "net/v" + version, "a".repeat(40), null, null);
    }

    private static JwtAuthenticationToken user(String group) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("test")
                .header("alg", "HS256").claim("iss", ISSUER).claim("groups", List.of(group)).build(), List.of());
    }

    private static Response<List<Team>> teams(String group) {
        Team team = mock(Team.class, RETURNS_DEEP_STUBS);
        when(team.getAttributes().getName()).thenReturn(group);
        Response<List<Team>> response = new Response<>();
        response.setData(List.of(team));
        return response;
    }
}
