package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.module.Module;
import io.terrakube.client.model.organization.module.ModuleAttributes;
import io.terrakube.client.model.organization.module.Relationships;
import io.terrakube.client.model.organization.module.SshData;
import io.terrakube.client.model.organization.workspace.VcsData;
import io.terrakube.client.model.response.Response;
import io.terrakube.common.storage.ModuleArchivePath;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.ModuleWebServiceImpl;
import io.terrakube.registry.controller.StorageExceptionHandler;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.local.LocalStorageServiceImpl;
import io.terrakube.registry.service.git.GitServiceImpl;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.search.CommonSearchService;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.cache.CacheManager;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static io.terrakube.registry.service.module.ModuleVersionResponses.response;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Downloads around a tag that moves, or is deleted and created again, with two registry replicas on one storage. The
 * repository, the clones, the storage and the caches are real; the API is a stub that this test refreshes.
 */
class ModuleServiceImplMovedTagTest {

    private static final String MODULE = "/terraform/modules/v1/org/module/aws/1.0.0/";

    @TempDir
    Path tempDir;

    private String userHome;
    private Path repository;
    private final RegistryModuleClient api = mock(RegistryModuleClient.class);
    private final TerrakubeClient terrakubeClient = mock(TerrakubeClient.class);
    private Replica first;
    private Replica second;

    // The version row as the API has it.
    private String row = UUID.randomUUID().toString();
    private String commit;
    private String status = "active";
    private String gitTag = "v1.0.0";
    private String folder;
    private String legacyArchiveKey;

    /** One registry process: caches and a storage client of its own. */
    private class Replica {
        final CacheManager caches = new CacheConfig().cacheManager(new OpenRegistryProperties());
        final MockMvc mockMvc;
        // Set to hold the next clone after it fetched the tag and before its archive is stored.
        volatile CountDownLatch cloned;
        volatile CountDownLatch resume;

        Replica() {
            GitServiceImpl git = new GitServiceImpl(mock(ServerKeyDatabase.class));
            StorageService storage = LocalStorageServiceImpl.builder().registryHostname("")
                    .gitService((download, handler) -> git.withModuleZip(download, zip -> {
                        CountDownLatch reached = cloned;
                        if (reached != null) {
                            cloned = null;
                            reached.countDown();
                            await(resume);
                        }
                        handler.accept(zip);
                    })).build();
            CommonSearchService search = new CommonSearchService(null) {
                @Override
                public String getOrganizationId(String organizationName) {
                    return "org-id";
                }
            };
            ModuleAuthorizationService authorization = mock(ModuleAuthorizationService.class);
            when(authorization.isAuthorized(any(), any())).thenReturn(true);
            ModuleService modules = new ModuleServiceImpl(terrakubeClient, storage, search, mock(RegistryVcsClient.class),
                    api, caches, new RegistryCacheKeys());
            mockMvc = MockMvcBuilders.standaloneSetup(new ModuleWebServiceImpl(modules, storage, null, authorization,
                    new ModuleInspectorService(storage))).setControllerAdvice(new StorageExceptionHandler()).build();
        }

        MockHttpServletResponse request(String path) {
            try {
                return mockMvc.perform(get(path)).andReturn().getResponse();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** What Terraform gets: the archive behind X-Terraform-Get. */
        String download() {
            MockHttpServletResponse download = request(MODULE + "download");
            assertThat(download.getStatus()).isEqualTo(204);
            MockHttpServletResponse zip = request(download.getHeader("X-Terraform-Get"));
            assertThat(zip.getStatus()).isEqualTo(200);
            return mainTf(zip.getContentAsByteArray());
        }

        void versionCacheExpires() {
            caches.getCache(CacheConfig.MODULE_VERSION_CACHE).clear();
        }
    }

    @BeforeEach
    void setUp() {
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
        repository = tempDir.resolve("repo");
        first = new Replica();
        second = new Replica();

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
        when(api.search(any())).thenAnswer(invocation -> {
            synchronized (this) {
                RegistryModuleClient.Query query = invocation.getArgument(0);
                String key = query.query().contains("legacyArchiveKey") ? legacyArchiveKey : null;
                return row == null ? response("org", "module", folder)
                        : response("org", "module", folder,
                                new RegistryModuleClient.Version(row, "1.0.0", commit, gitTag, status, key));
            }
        });
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", userHome);
    }

    @Test
    void bothReplicasReuseAReturnedCommitAfterDeprecationAndTagDeletion() throws Exception {
        String original = commitAndTag("original");
        refresh(original);
        assertThat(first.download()).isEqualTo("original");
        refresh(commitAndTag("alternate"));
        assertThat(second.download()).isEqualTo("alternate");

        try (Git git = Git.open(repository.toFile());
                var walk = new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
            git.tagDelete().setTags("v1.0.0").call();
            var returned = walk.parseCommit(org.eclipse.jgit.lib.ObjectId.fromString(original));
            git.tag().setName("v1.0.0").setObjectId(returned).setAnnotated(false).setSigned(false).call();
        }
        refresh(original);
        status = "deprecated";
        deleteTag();
        first.versionCacheExpires();
        second.versionCacheExpires();

        assertThat(first.download()).isEqualTo("original");
        assertThat(second.download()).isEqualTo("original");
        assertThat(archives()).hasSize(2);
    }

    @Test
    void warmReplicasServeTheNewCommitAfterTheCleanup() throws Exception {
        refresh(commitAndTag("one"));
        assertThat(first.download()).isEqualTo("one");
        assertThat(second.download()).isEqualTo("one");

        Runnable cleanup = refresh(commitAndTag("two"));
        cleanup.run();

        assertThat(first.download()).isEqualTo("two");
        assertThat(second.download()).isEqualTo("two");
        assertThat(archives()).hasSize(1);
    }

    @Test
    void aDelayedCleanupOnlyDelaysTheNewCommitUntilTheVersionCacheExpires() throws Exception {
        refresh(commitAndTag("one"));
        assertThat(first.download()).isEqualTo("one");
        assertThat(second.download()).isEqualTo("one");

        Runnable cleanup = refresh(commitAndTag("two"));
        assertThat(first.download()).isEqualTo("one");
        first.versionCacheExpires();
        second.versionCacheExpires();
        assertThat(first.download()).isEqualTo("two");
        assertThat(second.download()).isEqualTo("two");

        cleanup.run();
        assertThat(archives()).hasSize(1);
        assertThat(first.download()).isEqualTo("two");
        assertThat(second.download()).isEqualTo("two");
    }

    @ParameterizedTest(name = "recreated={0}, cleanupBeforeTheCloneEnds={1}")
    @CsvSource({"false,true", "false,false", "true,true", "true,false"})
    void aSlowCloneOfTheOldCommitNeverBringsItBack(boolean recreated, boolean cleanupFirst) throws Exception {
        refresh(commitAndTag("one"));
        assertThat(first.download()).isEqualTo("one");
        assertThat(second.download()).isEqualTo("one");
        refresh(commitAndTag("two")).run();

        CountDownLatch cloned = new CountDownLatch(1);
        first.resume = new CountDownLatch(1);
        first.cloned = cloned;
        CompletableFuture<String> slow = CompletableFuture.supplyAsync(first::download);
        await(cloned);

        Runnable cleanup;
        if (recreated) {
            cleanup = refresh(null);
            cleanup.run();
            assertThat(second.request(MODULE + "download").getStatus()).isEqualTo(404);
            row = UUID.randomUUID().toString();
            refresh(commitAndTag("three"));
        } else {
            cleanup = refresh(commitAndTag("three"));
        }
        if (cleanupFirst) {
            cleanup.run();
        }
        assertThat(second.download()).isEqualTo("three");

        first.resume.countDown();
        assertThat(slow.get(30, TimeUnit.SECONDS)).isEqualTo("three");
        assertThat(second.download()).isEqualTo("three");
        cleanup.run();
        assertThat(first.download()).isEqualTo("three");
        assertThat(second.download()).isEqualTo("three");
        assertThat(archives()).hasSize(1);
    }

    @Test
    void aDeletedVersionIsNotServedEvenWhileItsArchiveIsStillStored() throws Exception {
        refresh(commitAndTag("one"));
        String zip = first.request(MODULE + "download").getHeader("X-Terraform-Get");

        refresh(null);
        first.versionCacheExpires();

        assertThat(archives()).hasSize(1);
        assertThat(first.request(MODULE + "download").getStatus()).isEqualTo(404);
        assertThat(first.request(zip).getStatus()).isEqualTo(404);
        assertThat(first.request(MODULE + "details").getStatus()).isEqualTo(404);
    }

    @Test
    void aTagThatMovedBeforeTheRefreshSawItIsNotStoredUnderTheOldCommit() throws Exception {
        refresh(commitAndTag("one"));
        String moved = commitAndTag("two");

        assertThat(first.request(MODULE + "download").getStatus()).isEqualTo(503);
        assertThat(archives()).isEmpty();

        refresh(moved);
        assertThat(first.download()).isEqualTo("two");
    }

    @Test
    void anotherModuleFolderIsAnotherArchive() throws Exception {
        Files.createDirectories(repository.resolve("nested"));
        Files.writeString(repository.resolve("nested/main.tf"), "nested");
        refresh(commitAndTag("root"));
        assertThat(first.download()).isEqualTo("root");

        folder = "nested";
        first.versionCacheExpires();

        assertThat(first.download()).isEqualTo("nested");
    }

    @Test
    void moduleDetailsFollowTheTag() throws Exception {
        refresh(commitAndTag("output \"one\" {}"));
        assertThat(first.request(MODULE + "details").getContentAsString()).contains("one");

        refresh(commitAndTag("output \"two\" {}")).run();

        assertThat(first.request(MODULE + "details").getContentAsString()).contains("two").doesNotContain("one");
    }

    @Test
    void aRenamedTagAtTheSameCommitIsClonedUnderItsNewNameOnAColdDownload() throws Exception {
        // v1.0.0 at a commit, downloaded and stored under that commit.
        refresh(commitAndTag("one"));
        assertThat(first.download()).isEqualTo("one");

        // The stored archive is gone (a cleanup deleted it), but the version cache still holds the row with the old
        // tag: the next download is cold and resolves from that stale row.
        Files.delete(archives().get(0));
        assertThat(archives()).isEmpty();

        // The tag is renamed to 1.0.0 at the same commit. The commit, and so the archive key, do not change, but the
        // old tag v1.0.0 no longer exists. The API now reports the new tag.
        renameTag("v1.0.0", "1.0.0");
        gitTag = "1.0.0";

        // A cold download must re-resolve to the new tag rather than clone the deleted v1.0.0. Without the gitTag
        // check in requireUnchanged, the stale cached row packs v1.0.0 and the clone fails.
        assertThat(first.download()).isEqualTo("one");
    }

    @Test
    void aMovedDeprecatedVersionCannotUseThePreviousCommitsLegacyArchive() throws Exception {
        Path legacy = upgradeWithArchive("original");

        // Refresh has recorded the new target but the asynchronous cleanup hasn't run.
        refresh(commitAndTag("replacement"));
        status = "deprecated";
        deleteTag();
        for (Replica replica : List.of(first, second)) {
            replica.versionCacheExpires();
            assertThatThrownBy(() -> replica.request(MODULE + "download"))
                    .hasStackTraceContaining("Failed to clone tag v1.0.0");
        }
        assertThat(legacy).exists();

        try (Git git = Git.open(repository.toFile())) {
            git.tag().setName("v1.0.0").setAnnotated(false).setSigned(false).call();
        }
        assertThat(second.download()).isEqualTo("replacement");
        assertThat(first.download()).isEqualTo("replacement");
    }

    private Path upgradeWithArchive(String content) throws Exception {
        refresh(commitAndTag(content));
        assertThat(first.download()).isEqualTo(content);
        legacyArchiveKey = ModuleArchivePath.legacyArchiveKey("org", "module", "aws", "1.0.0", row, commit, folder);
        return Files.move(archives().get(0), moduleDirectory().resolve("1.0.0/module.zip"));
    }

    @Test
    void theLegacyArchiveIsBoundToTheOriginalRowAndFolder() throws Exception {
        upgradeWithArchive("original");
        status = "deprecated";
        deleteTag();
        gitTag = "1.0.0";
        assertThat(second.download()).isEqualTo("original");
        folder = "different";
        first.versionCacheExpires();
        assertThatThrownBy(() -> first.request(MODULE + "download")).hasStackTraceContaining("Failed to clone tag 1.0.0");

        folder = null;
        row = UUID.randomUUID().toString();
        legacyArchiveKey = null;
        second.versionCacheExpires();
        assertThatThrownBy(() -> second.request(MODULE + "download")).hasStackTraceContaining("Failed to clone tag 1.0.0");
    }

    @Test
    void aDeprecatedVersionWithoutATagKeepsTheArchiveOfAnEarlierRelease() throws Exception {
        Path earlier = upgradeWithArchive("old");
        deleteTag();

        assertThatThrownBy(() -> second.request(MODULE + "download")).hasStackTraceContaining("Failed to clone tag v1.0.0");
        status = "deprecated";
        second.versionCacheExpires();
        assertThat(second.download()).isEqualTo("old");

        // The same version flipped back to active, with only the version cache expired, must not keep serving the
        // earlier zip from the path cache: an active version whose tag is gone cannot be served. Because the path
        // cache key and requireUnchanged include the status, the reactivated version re-resolves instead.
        status = "active";
        second.versionCacheExpires();
        assertThatThrownBy(() -> second.request(MODULE + "download")).hasStackTraceContaining("Failed to clone tag v1.0.0");

        status = "deprecated";
        second.versionCacheExpires();
        assertThat(second.download()).isEqualTo("old");

        Files.delete(earlier);
        second.versionCacheExpires();
        assertThatThrownBy(() -> second.request(MODULE + "download")).hasStackTraceContaining("Failed to clone tag v1.0.0");
    }

    /** Models a refresh. Tests can also force the previous archive to disappear, even for a tag move. */
    private synchronized Runnable refresh(String newCommit) {
        String outdated = newCommit == null ? ModuleArchivePath.ofVersion("1.0.0", row)
                : ModuleArchivePath.ofCommit("1.0.0", row, commit);
        if (newCommit == null) {
            row = null;
        }
        commit = newCommit;
        return () -> FileUtils.deleteQuietly(moduleDirectory().resolve(outdated).toFile());
    }

    private Path moduleDirectory() {
        return tempDir.resolve("home/.terraform-spring-boot/local/modules/org/module/aws");
    }

    private List<Path> archives() throws Exception {
        if (!Files.exists(moduleDirectory())) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(moduleDirectory())) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    private String commitAndTag(String content) throws Exception {
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), content);
            git.add().addFilepattern(".").call();
            git.commit().setMessage(content).setSign(false).call();
            git.tagDelete().setTags("v1.0.0").call();
            return git.tag().setName("v1.0.0").setAnnotated(false).setSigned(false).call().getObjectId().getName();
        }
    }

    private void deleteTag() throws Exception {
        try (Git git = Git.open(repository.toFile())) {
            git.tagDelete().setTags("v1.0.0").call();
        }
    }

    /** Tags the current commit under a new name and removes the old tag, so the commit is unchanged. */
    private void renameTag(String from, String to) throws Exception {
        try (Git git = Git.open(repository.toFile())) {
            git.tag().setName(to).setAnnotated(false).setSigned(false).call();
            git.tagDelete().setTags(from).call();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String mainTf(byte[] zip) {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.getName().equals("main.tf")) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("main.tf is not in the served archive");
    }
}
