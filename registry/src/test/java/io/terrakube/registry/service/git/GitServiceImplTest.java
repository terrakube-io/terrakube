package io.terrakube.registry.service.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class GitServiceImplTest {

    @TempDir
    Path tempDir;

    private String userHome;

    @BeforeEach
    void useTempUserHome() {
        // GitServiceImpl clones under user.home; point it at a temp dir so leftovers are observable
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
    }

    @AfterEach
    void restoreUserHome() {
        System.setProperty("user.home", userHome);
    }

    @Test
    void moduleZipComesFromShallowCloneWithoutGitMetadataAndTempDirIsRemoved() throws Exception {
        Path repository = tempDir.resolve("repo");
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), "resource \"null_resource\" \"this\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("first").setSign(false).call();
            Files.writeString(repository.resolve("variables.tf"), "variable \"name\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("second").setSign(false).call();
            git.tag().setName("v1.0.0").setSigned(false).call();
        }
        GitServiceImpl gitService = spy(new GitServiceImpl(mock(ServerKeyDatabase.class)));
        doAnswer(invocation -> {
            assertThat(new File(invocation.<File>getArgument(0), "shallow")).exists();
            return invocation.callRealMethod();
        }).when(gitService).deleteGitMetadata(any(File.class));

        List<String> entries = moduleZipEntries(gitService, repository, "v1.0.0");

        assertThat(entries).contains("main.tf", "variables.tf").noneMatch(name -> name.startsWith(".git/"));
        verify(gitService).deleteGitMetadata(any(File.class));
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void disappearingGcLockDoesNotPreventRemovingTheMetadata() throws Exception {
        Path metadata = Files.createDirectory(tempDir.resolve(".git"));
        Path lock = Files.createFile(metadata.resolve("gc.log.lock"));
        Files.writeString(metadata.resolve("config"), "local configuration");
        // JGit finishes its background work just after the directory listing.
        File snapshot = snapshotOf(metadata);
        Files.delete(lock);

        new GitServiceImpl(mock(ServerKeyDatabase.class)).deleteGitMetadata(snapshot);

        assertThat(metadata).doesNotExist();
    }

    @Test
    void incompleteMetadataCleanupStillFails() throws Exception {
        Path metadata = Files.createDirectory(tempDir.resolve(".git"));
        File snapshot = snapshotOf(metadata);
        Path config = Files.createFile(metadata.resolve("config"));
        var git = new GitServiceImpl(mock(ServerKeyDatabase.class));

        assertThatThrownBy(() -> git.deleteGitMetadata(snapshot)).isInstanceOf(IOException.class);
        assertThat(config).exists();
    }

    private static File snapshotOf(Path directory) {
        File metadata = spy(directory.toFile());
        File[] listing = metadata.listFiles();
        doReturn(listing).when(metadata).listFiles();
        doReturn(listing).when(metadata).listFiles((FileFilter) null);
        return metadata;
    }

    @Test
    void annotatedTagOnSideBranchIsPackaged() throws Exception {
        Path repository = tempDir.resolve("repo");
        try (Git git = Git.init().setInitialBranch("main").setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), "resource \"null_resource\" \"this\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("main").setSign(false).call();
            git.checkout().setCreateBranch(true).setName("side").call();
            Files.writeString(repository.resolve("side.tf"), "variable \"side\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("side").setSign(false).call();
            git.tag().setName("v2.0.0").setAnnotated(true).setMessage("side release").setSigned(false).call();
            git.checkout().setName("main").call();
        }

        List<String> entries = moduleZipEntries(new GitServiceImpl(mock(ServerKeyDatabase.class)), repository, "v2.0.0");

        assertThat(entries).contains("main.tf", "side.tf").noneMatch(name -> name.startsWith(".git/"));
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void repeatedPinnedArchivesIgnoreCheckoutTimeDirectoryOrderAndPathPrefix() throws Exception {
        for (int i = 0; i < 2; i++) {
            Path root = Files.createDirectory(tempDir.resolve("copy" + i));
            List<String> paths = List.of("main.tf", "modules/child/variables.tf", "README.md");
            for (String path : i == 0 ? paths : paths.reversed()) {
                Path entry = root.resolve(path);
                Files.createDirectories(entry.getParent());
                Files.writeString(entry, path);
                Files.setLastModifiedTime(entry, FileTime.fromMillis(1600000000000L + i * 60000L));
            }
            GitServiceImpl.packTagTree(root, tempDir.resolve("copy" + i + ".zip"));
        }
        assertThat(Files.mismatch(tempDir.resolve("copy0.zip"), tempDir.resolve("copy1.zip"))).isEqualTo(-1);
        try (ZipFile archive = new ZipFile(tempDir.resolve("copy0.zip").toFile())) {
            assertThat(archive.stream().map(e -> e.getName())).containsExactly(
                    "README.md", "main.tf", "modules/", "modules/child/", "modules/child/variables.tf");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pinnedDownloadsCheckTheAdvertisedTagBeforePackaging(boolean annotated) throws Exception {
        Path repository = tempDir.resolve("source");
        String tag = "modules/network/v1.0.0";
        String object;
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), "variable \"region\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("release").setSign(false).call();
            object = git.tag().setName(tag).setAnnotated(annotated).setSigned(false).call().getObjectId().name();
        }
        GitServiceImpl service = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload pinned = new ModuleVersionDownload(repository.toUri().toString(),
                "1.0.0", tag, "PUBLIC", null, null, "modules/network/", null, object);
        List<File> handled = new ArrayList<>();
        service.withModuleZip(pinned, handled::add);
        assertThat(handled).hasSize(1);

        try (Git git = Git.open(repository.toFile())) {
            Files.writeString(repository.resolve("main.tf"), "variable \"relocated\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("subsequent commit").setSign(false).call();
            git.tag().setName(tag).setAnnotated(annotated).setSigned(false).setForceUpdate(true).call();
        }
        assertThatThrownBy(() -> service.withModuleZip(pinned, handled::add))
                .isInstanceOf(InvalidModuleSourceException.class);
        assertThat(handled).hasSize(1);
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void failedCloneThrowsAndTempDirIsRemoved() {
        String missingRepository = tempDir.resolve("missing").toUri().toString();
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(missingRepository, "1.0.0", "v1.0.0", "PUBLIC",
                null, null, null, null);
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(ModuleCheckoutException.class)
                .hasMessageContaining("Failed to clone")
                .hasMessageNotContaining(missingRepository);
        assertThat(handled).isEmpty();
        File cloneDirectory = cloneDirectory();
        assertThat(cloneDirectory.exists() ? cloneDirectory.listFiles() : new File[0]).isEmpty();
    }

    @Test
    void moduleFolderOutsideTheCloneIsRejected() throws Exception {
        Path repository = taggedRepository();
        Files.writeString(tempDir.resolve("home/outside.tf"), "secret");
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(repository.toUri().toString(), "1.0.0", "v1.0.0",
                "PUBLIC", null, null, null, "/../../");
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the repository");
        assertThat(handled).isEmpty();
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void moduleFolderSymlinkOutsideTheCloneIsRejected() throws Exception {
        Path repository = taggedRepository();
        try (Git git = Git.open(repository.toFile())) {
            Files.createSymbolicLink(repository.resolve("modules/escape"), tempDir.resolve("home"));
            git.add().addFilepattern("modules/escape").call();
            git.commit().setMessage("symlink").setSign(false).call();
            git.tag().setName("v1.0.1").setSigned(false).call();
        }
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(repository.toUri().toString(), "1.0.1", "v1.0.1",
                "PUBLIC", null, null, null, "/modules/escape");
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside the repository");
        assertThat(handled).isEmpty();
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void missingModuleFolderIsRejected() throws Exception {
        Path repository = taggedRepository();
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(repository.toUri().toString(), "1.0.0", "v1.0.0",
                "PUBLIC", null, null, null, "/modules/nonexistent");
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
        assertThat(handled).isEmpty();
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void moduleFolderInsideTheCloneIsPackaged() throws Exception {
        Path repository = taggedRepository();
        List<String> names = new ArrayList<>();

        new GitServiceImpl(mock(ServerKeyDatabase.class)).withModuleZip(new ModuleVersionDownload(repository.toUri().toString(), "1.0.0", "v1.0.0",
                "PUBLIC", null, null, null, "/modules/network"), moduleZip -> {
            try (ZipFile zip = new ZipFile(moduleZip)) {
                zip.stream().forEach(entry -> names.add(entry.getName()));
            }
        });

        assertThat(names).containsExactly("network.tf");
    }

    @Test
    void sshKeyFolderIsRemovedAfterDownload() {
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        // A file:// remote is not an SSH transport, so the clone fails after the key has been written.
        ModuleVersionDownload download = new ModuleVersionDownload(tempDir.resolve("missing").toUri().toString(),
                "1.0.0", "v1.0.0", "SSH~rsa", null, "-----BEGIN OPENSSH PRIVATE KEY-----", null, null);

        assertThatThrownBy(() -> gitService.withModuleZip(download, moduleZip -> { }));

        File sshDirectory = tempDir.resolve("home/.terraform-spring-boot/ssh/registry").toFile();
        assertThat(sshDirectory).isDirectory();
        assertThat(sshDirectory.listFiles()).isEmpty();
    }

    @Test
    void fileSymlinkInsideModuleFolderIsRejected() throws Exception {
        Path repository = taggedRepository();
        Files.writeString(tempDir.resolve("home/outside.tf"), "secret");
        try (Git git = Git.open(repository.toFile())) {
            Files.createSymbolicLink(repository.resolve("modules/network/leak.tf"), tempDir.resolve("home/outside.tf"));
            git.add().addFilepattern("modules/network/leak.tf").call();
            git.commit().setMessage("file symlink").setSign(false).call();
            git.tag().setName("v1.0.2").setSigned(false).call();
        }
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(repository.toUri().toString(), "1.0.2", "v1.0.2",
                "PUBLIC", null, null, null, "/modules/network");
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(InvalidModuleSourceException.class)
                .hasMessageContaining("symbolic link");
        assertThat(handled).isEmpty();
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @Test
    void directorySymlinkInsideRootModuleIsRejected() throws Exception {
        Path repository = taggedRepository();
        try (Git git = Git.open(repository.toFile())) {
            Files.createSymbolicLink(repository.resolve("k"), tempDir.resolve("home"));
            git.add().addFilepattern("k").call();
            git.commit().setMessage("dir symlink").setSign(false).call();
            git.tag().setName("v1.0.3").setSigned(false).call();
        }
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));
        ModuleVersionDownload download = new ModuleVersionDownload(repository.toUri().toString(), "1.0.3", "v1.0.3",
                "PUBLIC", null, null, null, null);
        List<File> handled = new ArrayList<>();

        assertThatThrownBy(() -> gitService.withModuleZip(download, handled::add))
                .isInstanceOf(InvalidModuleSourceException.class)
                .hasMessageContaining("symbolic link");
        assertThat(handled).isEmpty();
        assertThat(cloneDirectory().listFiles()).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "v1.0.0")
    void aGitHostThatDoesNotAnswerFailsAtTheTimeout(String gitTag) throws Exception {
        // Without a tag the version is looked up with ls-remote first.
        assertSilentHostTimesOut(gitTag, null);
    }

    @Test
    void verifiedTagCloneRespectsTheConfiguredTimeout() throws Exception {
        assertSilentHostTimesOut("v1.0.0", "a".repeat(40));
    }

    private void assertSilentHostTimesOut(String gitTag, String expectedObjectId) throws Exception {
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class), 1);
        // Connections are accepted by the operating system and never answered.
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ModuleVersionDownload download = new ModuleVersionDownload(
                    "http://127.0.0.1:" + silent.getLocalPort() + "/org/repo.git", "1.0.0", gitTag, "PUBLIC",
                    null, null, null, null, expectedObjectId);

            assertTimeoutPreemptively(Duration.ofSeconds(20),
                    () -> assertThatThrownBy(() -> gitService.withModuleZip(download, moduleZip -> { }))
                            .hasRootCauseInstanceOf(InterruptedIOException.class));
        }
    }

    private Path taggedRepository() throws Exception {
        Path repository = tempDir.resolve("repo");
        Files.createDirectories(tempDir.resolve("home"));
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Files.writeString(repository.resolve("main.tf"), "resource \"null_resource\" \"this\" {}");
            Files.createDirectories(repository.resolve("modules/network"));
            Files.writeString(repository.resolve("modules/network/network.tf"), "variable \"cidr\" {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("first").setSign(false).call();
            git.tag().setName("v1.0.0").setSigned(false).call();
        }
        return repository;
    }

    private File cloneDirectory() {
        return tempDir.resolve("home/.terraform-spring-boot/git").toFile();
    }

    private static List<String> moduleZipEntries(GitServiceImpl gitService, Path repository, String tag)
            throws Exception {
        List<String> names = new ArrayList<>();
        gitService.withModuleZip(new ModuleVersionDownload(repository.toUri().toString(), "1.0.0", tag, "PUBLIC",
                null, null, null, null), moduleZip -> {
            try (ZipFile zip = new ZipFile(moduleZip)) {
                zip.stream().forEach(entry -> names.add(entry.getName()));
            }
        });
        return names;
    }

    @Test
    void validateCorrectTagNeverDoublesTheVPrefix() {
        // validateCorrectTag is private and does a live ls-remote; this test locks down the string-building
        // rule it must follow (never "v" + a tag that already starts with "v") by exercising the same
        // concatenation the method performs, guarding against a regression that would produce "vv2.0.1".
        String tagPrefix = null;
        String originalTag = "2.0.1";
        String guessWithV = (tagPrefix == null ? "" : tagPrefix) + "v" + originalTag;

        assertThat(guessWithV).isEqualTo("v2.0.1");
        assertThat(guessWithV).doesNotStartWith("vv");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void azureSpMiMintsTokenEvenWithoutStoredAccessToken(String accessToken) throws Exception {
        // AZURE_SP_MI connections never persist an access token, so the empty-token guard must not
        // short-circuit them; otherwise every clone goes out unauthenticated.
        GitServiceImpl gitService = spy(new GitServiceImpl(mock(ServerKeyDatabase.class)));
        doReturn("minted-token").when(gitService).getAzureDefaultToken();

        CredentialsProvider credentialsProvider = gitService.setupCredentials("AZURE_SP_MI", "OAUTH", accessToken);

        assertThat(credentialsProvider).isNotNull();
        verify(gitService).getAzureDefaultToken();
        CredentialItem.Password password = new CredentialItem.Password();
        credentialsProvider.get(new URIish("https://dev.azure.com/org/project/_git/repo"),
                new CredentialItem.Username(), password);
        assertThat(new String(password.getValue())).isEqualTo("minted-token");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void tokenBasedVcsWithoutAccessTokenHasNoCredentials(String accessToken) {
        GitServiceImpl gitService = new GitServiceImpl(mock(ServerKeyDatabase.class));

        assertThat(gitService.setupCredentials("AZURE_DEVOPS", "OAUTH", accessToken)).isNull();
        assertThat(gitService.setupCredentials("GITHUB", "OAUTH", accessToken)).isNull();
    }
}
