package io.terrakube.registry.service.cache;

import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.local.LocalStorageServiceImpl;
import io.terrakube.registry.service.git.GitServiceImpl;
import io.terrakube.registry.service.git.ModuleVersionDownload;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.module.ModuleService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RegistryArchiveCacheTest {
    @EnableCaching
    static class Caching {}

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void movingATagReparsesTheExistingVersionOnlyZip(@TempDir Path temp) throws Exception {
        String home = System.getProperty("user.home");
        Path repo = temp.resolve("repository");
        try (Git git = Git.init().setDirectory(repo.toFile()).call();
             var replica = new AnnotationConfigApplicationContext()) {
            System.setProperty("user.home", temp.resolve("home").toString());
            var storage = LocalStorageServiceImpl.builder().registryHostname("https://registry.example.test")
                    .gitService(new GitServiceImpl(mock(ServerKeyDatabase.class))).build();
            replica.register(Caching.class, CacheConfig.class, RegistryCacheKeys.class, ModuleInspectorService.class);
            replica.registerBean(StorageService.class, () -> storage);
            replica.registerBean(ModuleService.class, () -> mock(ModuleService.class));
            replica.registerBean(OpenRegistryProperties.class, OpenRegistryProperties::new);
            replica.refresh();

            var inspector = replica.getBean(ModuleInspectorService.class);
            var keys = replica.getBean(RegistryCacheKeys.class);
            var feed = mock(RegistryChangeClient.class);
            var poller = new RegistryChangePoller(feed, keys);
            var cursor = UUID.randomUUID();
            when(feed.changes(null)).thenReturn(new RegistryChangeClient.Page(cursor, true, List.of()));
            when(feed.changes(cursor)).thenReturn(new RegistryChangeClient.Page(UUID.randomUUID(), false,
                    List.of(new RegistryChangeClient.Change("module", "org", "network", "aws"))));

            tag(git, repo, "original", "v1.0.0");
            var release = download(repo, "1.0.0");
            storage.searchModule("org", "network", "aws", release);
            inspector.details("org", "network", "aws", "1.0.0", "");
            poller.poll();
            var cached = inspector.details("org", "network", "aws", "1.0.0", "");
            assertThat(cached.readme()).isEqualTo("original");

            tag(git, repo, "replacement", "v1.0.0");
            assertThat(inspector.details("org", "network", "aws", "1.0.0", "")).isSameAs(cached);
            poller.poll();
            // A feed event changes the in-memory key. It never overwrites an existing version-only archive.
            storage.searchModule("org", "network", "aws", release);
            var reloaded = inspector.details("org", "network", "aws", "1.0.0", "");
            assertThat(reloaded).isNotSameAs(cached);
            assertThat(reloaded.readme()).isEqualTo("original");

            git.tag().setName("v1.0.1").setSigned(false).call();
            storage.searchModule("org", "network", "aws", download(repo, "1.0.1"));
            assertThat(inspector.details("org", "network", "aws", "1.0.1", "").readme()).isEqualTo("replacement");
        } finally {
            System.setProperty("user.home", home);
        }
    }

    private static void tag(Git git, Path repo, String readme, String tag) throws Exception {
        Files.writeString(repo.resolve("README.md"), readme);
        git.add().addFilepattern(".").call();
        git.commit().setMessage(readme).setSign(false).call();
        git.tag().setName(tag).setForceUpdate(true).setSigned(false).call();
    }

    private static ModuleVersionDownload download(Path repo, String version) {
        return new ModuleVersionDownload(repo.toUri().toString(), version, "v" + version, "PUBLIC",
                null, null, null, null);
    }
}
