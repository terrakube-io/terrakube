package io.terrakube.registry.controller;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.response.Response;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.plugin.storage.local.LocalStorageServiceImpl;
import io.terrakube.registry.service.ReadMeServiceImpl;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.cache.RegistryChangeClient;
import io.terrakube.registry.service.cache.RegistryChangePoller;
import io.terrakube.registry.service.git.GitService;
import io.terrakube.registry.service.git.GitServiceImpl;
import io.terrakube.registry.service.git.ModuleVersionDownload;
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
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Two separately cached replicas, one real local object store and a movable local Git tag. */
@Isolated("Git and local storage create files under user.home")
class SharedTagArchiveTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final UUID VERSION = UUID.randomUUID();
    private static final UUID CONSUMER = UUID.randomUUID();
    private static final Grant GRANT = new Grant(UUID.randomUUID(), CONSUMER);
    private static final String ISSUER = "https://identity.example.org";
    private static final String BASE = "https://registry.example.org";
    private static final String TAG = "net/v1.0.0";
    private static final String ADDRESS = "/terraform/modules/v1/download/publisher/network/aws/1.0.0/module.zip";
    private final JwtAuthenticationToken owner = user("source-team");
    private final JwtAuthenticationToken consumer = user("consumer-team");
    private final RegistryModuleCatalogClient elide = mock(RegistryModuleCatalogClient.class);
    private final ModuleService modules = mock(ModuleService.class);
    private final GitService git = spy(new GitServiceImpl(mock(ServerKeyDatabase.class)));
    private final StorageService storage = spy(LocalStorageServiceImpl.builder()
            .gitService(git).registryHostname(BASE).build());
    private final ModuleDownloadTicketService tickets = new ModuleDownloadTicketService("Y2FjaGUtdGVzdA", 300);

    @TempDir Path root;
    private String home;
    private Path repo;
    private String commit;
    private String tagName = TAG;
    private List<Grant> grants = List.of(GRANT);

    @BeforeEach
    void setUp() throws Exception {
        home = System.getProperty("user.home");
        System.setProperty("user.home", root.resolve("home").toString());
        repo = root.resolve("source");
        Git.init().setDirectory(repo.toFile()).call().close();
        moveTag("first");
        when(elide.search(any())).thenAnswer(invocation -> {
            String filter = invocation.<Query>getArgument(0).variables().get("release");
            String value = filter.startsWith("version==") ? filter.substring(9).split(";")[0] : "1.0.0";
            String name = "1.0.0".equals(value) ? tagName : "net/v" + value;
            Release row = new Release(VERSION, value, "active", name, commit, null, null);
            PublishedModule module = new PublishedModule(MODULE, "network", "aws", "net/", "module",
                    new Connection<>(grants.stream().map(Edge::new).toList()), one(row));
            return new Result(new Data(one(new Publisher(OWNER, "publisher", one(module)))), List.of());
        });
        when(modules.sharedSource(any())).thenAnswer(call -> {
            var tag = call.<SharedModuleAccess.Tag>getArgument(0);
            return source(tag.gitTag(), tag.commit());
        });
        when(modules.getModuleVersionPath("publisher", "network", "aws", "1.0.0"))
                .thenAnswer(call -> storage.searchModule("publisher", "network", "aws", source(tagName, null)));
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", home);
    }

    private ModuleVersionDownload source(String name, String object) {
        return new ModuleVersionDownload(repo.toUri().toString(), "1.0.0", name, "PUBLIC",
                null, null, "net/", "module", object);
    }

    private static <T> Connection<T> one(T item) {
        return new Connection<>(List.of(new Edge<>(item)));
    }

    private void moveTag(String value) throws Exception {
        try (Git repoGit = Git.open(repo.toFile())) {
            Path folder = Files.createDirectories(repo.resolve("module"));
            Files.writeString(folder.resolve("README.md"), value);
            Files.writeString(folder.resolve("main.tf"), "variable \"" + value + "\" {}");
            repoGit.add().addFilepattern(".").call();
            repoGit.commit().setMessage(value).setSign(false).call();
            commit = repoGit.tag().setName(TAG).setAnnotated(true).setSigned(false)
                    .setForceUpdate(true).call().getObjectId().name();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCaching
    @Import({CacheConfig.class, RegistryCacheKeys.class, ModuleArchiveHistory.class,
            SharedModuleAccess.class, SharedModuleDownloads.class})
    static class Caches {}

    private final class Replica implements AutoCloseable {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        final RegistryChangeClient feed = mock(RegistryChangeClient.class);
        final RegistryChangePoller poller;
        final ModuleWebServiceImpl controller;
        final ReadMeWebServiceImpl readme;
        UUID cursor;

        Replica(GitService checkout) {
            var api = mock(TerrakubeClient.class);
            var search = mock(CommonSearchService.class);
            when(search.getOrganizationId("publisher")).thenReturn(OWNER.toString());
            doReturn(teams("source-team")).when(api).getAllTeams(OWNER.toString());
            doReturn(teams("consumer-team")).when(api).getAllTeams(CONSUMER.toString());
            var auth = new ModuleAuthorizationService(search, api, ISSUER, "owner", "DEX");
            var config = new OpenRegistryProperties();
            config.setHostname(BASE);
            context.register(Caches.class);
            context.registerBean(GitService.class, () -> checkout);
            context.registerBean(StorageService.class, () -> storage);
            context.registerBean(ModuleService.class, () -> modules);
            context.registerBean(RegistryModuleCatalogClient.class, () -> elide);
            context.registerBean(OpenRegistryProperties.class, () -> config);
            context.registerBean(ModuleAuthorizationService.class, () -> auth);
            context.registerBean(ModuleDownloadTicketService.class, () -> tickets);
            context.refresh();
            poller = new RegistryChangePoller(feed, context.getBean(RegistryCacheKeys.class));
            controller = new ModuleWebServiceImpl(modules, storage, tickets, auth,
                    mock(ModuleInspectorService.class));
            controller.sharedModules = context.getBean(SharedModuleDownloads.class);
            readme = new ReadMeWebServiceImpl(modules, mock(ReadMeServiceImpl.class), storage, auth);
            readme.sharedModules = controller.sharedModules;
            context.getBean(RegistryCacheKeys.class).moduleRegistryKeys()
                    .generate(this, null, "publisher", "unrelated", "aws");
            changed();
        }

        void changed() {
            UUID next = UUID.randomUUID();
            when(feed.changes(cursor)).thenReturn(new RegistryChangeClient.Page(next, cursor == null, cursor == null
                    ? List.of() : List.of(new RegistryChangeClient.Change("module", "publisher", "network", "aws"))));
            poller.poll();
            cursor = next;
        }

        String ticket(JwtAuthenticationToken caller) {
            var response = controller.getModuleVersionPath("publisher", "network", "aws", "1.0.0", caller);
            assertThat(response.getStatusCode().value()).isEqualTo(204);
            String path = response.getHeaders().getFirst("X-Terraform-Get");
            assertThat(path).startsWith(BASE + ADDRESS + "?ticket=");
            return path.substring(path.indexOf("?ticket=") + 8);
        }

        ResponseEntity<?> download(String ticket) {
            return controller.getModuleZip("publisher", "network", "aws", "1.0.0",
                    ticket, null, new MockHttpServletRequest());
        }

        byte[] bytes(String ticket) throws IOException {
            var response = download(ticket);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            if (response.getBody() instanceof byte[] legacy) {
                return legacy;
            }
            try (var in = ((InputStreamResource) response.getBody()).getInputStream()) {
                return in.readAllBytes();
            }
        }

        void verifyDocs(JwtAuthenticationToken caller, String expected) {
            var details = controller.getModuleDetails("publisher", "network", "aws", "1.0.0", "", caller);
            assertThat(details.getBody().readme()).isEqualTo(expected);
            assertThat(details.getBody().variables().getFirst().name()).isEqualTo(expected);
            var body = readme.getModuleVersionPath("publisher", "network", "aws", "1.0.0", caller);
            assertThat(body.getBody().getContent()).isEqualTo(expected);
        }

        @Override public void close() {
            context.close();
        }
    }

    private static void contains(byte[] zip, String expected) {
        assertThat(ModuleInspectorService.inspectArchive(new ByteArrayInputStream(zip), "").readme()).isEqualTo(expected);
    }

    @Test
    void privateLookupChecksHistoryOncePerColdModuleAcrossAllVersions() {
        grants = List.of();
        try (Replica a = new Replica(git)) {
            clearInvocations(elide);
            var address = new Address("publisher", "network", "aws");
            for (int pass = 0; pass < 3; pass++) {
                for (int i = 0; i < 20; i++) {
                    var version = a.controller.sharedModules.publication(address, "1.0." + i);
                    assertThat(version.removed()).isFalse();
                    assertThat(version.tag()).isNull();
                }
            }
            verify(elide, times(20)).search(any());
            verify(storage).objectExists(startsWith("module-sharing/"));
            verifyNoMoreInteractions(storage);
            verifyNoInteractions(git, modules);
            a.changed();
            a.controller.sharedModules.publication(address, "1.0.0");
            verify(storage, times(2)).objectExists(startsWith("module-sharing/"));
        }
    }

    @Test
    void aPreviouslyPrivateArchiveStaysUsableOfflineButCannotMaskASharedTagMove() throws Exception {
        grants = List.of();
        try (Replica a = new Replica(git); Replica b = new Replica(git)) {
            String old = a.ticket(owner);
            contains(b.bytes(old), "first");
            verify(storage, times(2)).objectExists(startsWith("module-sharing/"));
            clearInvocations(git);
            contains(a.bytes(a.ticket(owner)), "first");
            verifyNoInteractions(git);
            verify(storage, times(2)).objectExists(startsWith("module-sharing/"));

            grants = List.of(GRANT);
            a.changed();
            b.changed();
            String first = a.ticket(owner);
            assertThat(first).startsWith("tag.");
            byte[] before = b.bytes(first);
            contains(before, "first");
            assertThat(a.bytes(b.ticket(consumer))).isEqualTo(before);
            a.verifyDocs(owner, "first");

            moveTag("second");
            a.changed();
            b.changed();
            assertThat(b.download(first).getStatusCode().value()).isEqualTo(403);
            clearInvocations(elide);
            String second = a.ticket(owner);
            byte[] after = a.bytes(second);
            contains(after, "second");
            // Owner metadata is loaded exactly once for this generation.
            assertThat(a.bytes(a.ticket(owner))).isEqualTo(after);
            a.verifyDocs(owner, "second");
            verify(elide, times(1)).search(any());
            assertThat(b.bytes(b.ticket(consumer))).isEqualTo(after);
            b.verifyDocs(consumer, "second");
            assertThat(b.bytes(second)).isEqualTo(after);
            // A legacy ticket still addresses the current release of this module.
            assertThat(b.bytes(old)).isEqualTo(after);
            contains(storage.downloadModule("publisher", "network", "aws", "1.0.0"), "first");

            String shared = b.ticket(consumer);
            grants = List.of();
            a.changed();
            b.changed();
            assertThat(b.download(shared).getStatusCode().value()).isEqualTo(403);
            clearInvocations(git);
            assertThat(a.bytes(a.ticket(owner))).isEqualTo(after);
            try (Replica restarted = new Replica(git)) {
                assertThat(restarted.bytes(restarted.ticket(owner))).isEqualTo(after);
            }
            verifyNoInteractions(git);
            verify(storage).writeObject(startsWith("module-sharing/"), any(), eq("text/plain"));
        }
    }

    // A refresh records the same annotated tag object under the other accepted spelling.
    private GitService renameOnFirstClone(Runnable afterRename) {
        return (download, handler) -> {
            if (TAG.equals(tagName)) {
                try (Git local = Git.open(repo.toFile())) {
                    var repository = local.getRepository();
                    tagName = "net/1.0.0";
                    var alias = repository.updateRef("refs/tags/" + tagName);
                    alias.setNewObjectId(repository.resolve("refs/tags/" + TAG));
                    assertThat(alias.update()).isEqualTo(RefUpdate.Result.NEW);
                    var old = repository.updateRef("refs/tags/" + TAG);
                    old.setForceUpdate(true);
                    assertThat(old.delete()).isEqualTo(RefUpdate.Result.FORCED);
                    afterRename.run();
                }
            }
            git.withModuleZip(download, handler);
        };
    }

    @Test
    void coldPublisherDownloadSurvivesAnAliasChangeBeforeThePollerCatchesUp() throws Exception {
        try (Replica a = new Replica(renameOnFirstClone(() -> {})); Replica b = new Replica(git)) {
            byte[] published = b.bytes(a.ticket(owner));
            contains(published, "first");
            assertThat(a.bytes(b.ticket(consumer))).isEqualTo(published);
            verify(git, times(2)).withModuleZip(any(), any());
        }
    }

    @Test
    void coldConsumerDownloadSurvivesAnAliasChangeForTheSameGrant() throws Exception {
        try (Replica a = new Replica(renameOnFirstClone(() -> {})); Replica b = new Replica(git)) {
            byte[] shared = b.bytes(a.ticket(consumer));
            contains(shared, "first");
            assertThat(a.bytes(b.ticket(owner))).isEqualTo(shared);
            verify(git, times(2)).withModuleZip(any(), any());
        }
    }

    @Test
    void storageFailureDoesNotSendConsumersBackToTheCatalogue() throws Exception {
        doThrow(new StorageUnavailableException("Object store offline", null))
                .when(storage).objectExists(startsWith("shared-modules/"));
        try (Replica a = new Replica(git)) {
            clearInvocations(elide);
            assertThatThrownBy(() -> a.ticket(consumer)).isInstanceOf(StorageUnavailableException.class);
            verify(elide).search(any());
            verifyNoInteractions(git);
        }
    }

    @Test
    void aNewGitObjectUnderAnAliasCannotReplaceTheRequestedOne() throws Exception {
        try (Replica a = new Replica(renameOnFirstClone(() -> commit = "a".repeat(40)))) {
            assertThatThrownBy(() -> a.ticket(owner)).isInstanceOf(StorageUnavailableException.class);
            verify(git).withModuleZip(any(), any());
            verify(storage, never()).writeObject(startsWith("shared-modules/"), any(), any());
        }
    }

    @Test
    void changingTheGrantDuringAnAliasChangeDoesNotRetryTheClone() throws Exception {
        try (Replica a = new Replica(renameOnFirstClone(() ->
                grants = List.of(new Grant(UUID.randomUUID(), CONSUMER))))) {
            assertThatThrownBy(() -> a.ticket(consumer)).isInstanceOf(StorageUnavailableException.class);
            verify(git).withModuleZip(any(), any());
            verify(storage, never()).writeObject(startsWith("shared-modules/"), any(), any());
        }
    }

    @Test
    void lateOldCloneOnAnotherReplicaCannotReplaceTheNewArchiveOrIssueAStaleTicket() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var pause = new AtomicBoolean(true);
        GitService slow = (download, handler) -> git.withModuleZip(download, file -> {
            if (pause.compareAndSet(true, false)) {
                started.countDown();
                try {
                    assertThat(finish.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }
            handler.accept(file);
        });
        try (Replica a = new Replica(slow); Replica b = new Replica(git);
                var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> a.ticket(owner));
            byte[] expected;
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                moveTag("second");
                a.changed();
                expected = b.bytes(b.ticket(owner));
                contains(expected, "second");
            } finally {
                finish.countDown();
            }
            assertThatThrownBy(() -> first.get(15, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(StorageUnavailableException.class);
            assertThat(a.bytes(b.ticket(consumer))).isEqualTo(expected);
            assertThat(b.bytes(a.ticket(owner))).isEqualTo(expected);
            verify(storage, times(2)).writeObject(startsWith("shared-modules/"), any(), eq("application/zip"));
        }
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
