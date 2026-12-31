package io.terrakube.api.plugin.module.preview;

import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.common.storage.ModulePreviewObject;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.TreeFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModulePreviewArchiveTest {

    @TempDir
    Path temp;
    private Path repo;
    private Git git;
    private ObjectId commit;

    @BeforeEach
    void init() throws Exception {
        repo = Files.createDirectory(temp.resolve("repo"));
        git = Git.init().setDirectory(repo.toFile()).call();
        Files.createDirectories(repo.resolve("modules/network"));
        Files.writeString(repo.resolve("modules/network/main.tf"), "# reviewed\n");
        Files.writeString(repo.resolve("README.md"), "repository");
        Files.writeString(repo.resolve("modules/network/outputs.tf"), "# outputs\n");
        commit = commitTree();
    }

    private ObjectId commitTree() throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setMessage("test").setAuthor("test", "test@example.org")
                .setCommitter("test", "test@example.org").call().toObjectId();
    }

    @AfterEach
    void close() {
        git.close();
    }

    @Test
    void exportsJustTheSelectedCommittedFolderAndProducesARepeatableDigest() throws Exception {
        Path first = temp.resolve("a.zip");
        Path next = temp.resolve("b.zip");
        String sha = ModulePreviewArchive.write(git.getRepository(), commit, "modules/network", first);
        Files.writeString(repo.resolve("modules/network/main.tf"), "# changed\n");
        Files.writeString(repo.resolve("modules/network/local.tfvars"), "ignored = true");
        commitTree();
        assertThat(ModulePreviewArchive.write(git.getRepository(), commit, "/modules/network/", next))
                .isEqualTo(sha).isEqualTo(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(first))));
        assertThat(Files.mismatch(first, next)).isEqualTo(-1);
        try (var archive = new ZipFile(next.toFile())) {
            assertThat(archive.stream().map(java.util.zip.ZipEntry::getName))
                    .containsExactly("main.tf", "outputs.tf");
            try (var input = archive.getInputStream(archive.getEntry("main.tf"))) {
                assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("# reviewed\n");
            }
        }
    }

    @Test
    void noGitMetadataOrUntrackedFilesAtRoot() throws Exception {
        Files.writeString(repo.resolve("local.tfvars"), "not_committed = true");
        Path zip = temp.resolve("root.zip");
        ModulePreviewArchive.write(git.getRepository(), commit, null, zip);
        try (var archive = new ZipFile(zip.toFile())) {
            assertThat(archive.stream().map(java.util.zip.ZipEntry::getName))
                    .containsExactly("README.md", "modules/network/main.tf", "modules/network/outputs.tf");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../modules", ".git", "modules/network/main.tf", "modules\\network", "missing"})
    void refusesUnusableModuleFolders(String folder) {
        assertThatThrownBy(() -> ModulePreviewArchive.write(git.getRepository(), commit, folder, temp.resolve("x.zip")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("422");
    }

    @Test
    void rejectsLinksWithoutFollowingThem() throws Exception {
        Files.createSymbolicLink(repo.resolve("modules/network/alias"), Path.of("main.tf"));
        ObjectId withLink = commitTree();
        assertThatThrownBy(() -> ModulePreviewArchive.write(git.getRepository(), withLink, null, temp.resolve("x.zip")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("422");
    }

    @Test
    void rejectsCaseCollisions() throws Exception {
        // Build the tree directly so case-insensitive filesystems exercise the same check.
        ObjectId collision;
        try (var writer = git.getRepository().newObjectInserter()) {
            var blob = writer.insert(Constants.OBJ_BLOB, new byte[0]);
            TreeFormatter tree = new TreeFormatter();
            tree.append("MAIN.tf", FileMode.REGULAR_FILE, blob);
            tree.append("main.tf", FileMode.REGULAR_FILE, blob);
            var author = new PersonIdent("test", "test@example.org");
            CommitBuilder builder = new CommitBuilder();
            builder.setAuthor(author);
            builder.setCommitter(author);
            builder.setTreeId(writer.insert(tree));
            builder.setMessage("Case collision");
            collision = writer.insert(builder);
            writer.flush();
        }
        assertThatThrownBy(() -> ModulePreviewArchive.write(git.getRepository(), collision, null, temp.resolve("x.zip")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("422");
    }

    @ParameterizedTest
    @ValueSource(strings = {".terraform/terraform.tfstate", ".terraform/providers/local", ".terraformrc",
            ".tofurc", "windows/TOFU.RC", "terraform.rc", ".terraform.d/credentials.tfrc.json", "workspace.tfstate", "test/STATE.TFSTATE.backup"})
    void refusesCommittedStateAndLocalCredentialsWithoutNamingTheFile(String path) throws Exception {
        Path file = repo.resolve("modules/network").resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "fixture-only");
        ObjectId unsafe = commitTree();
        assertThatThrownBy(() -> ModulePreviewArchive.write(git.getRepository(), unsafe, "modules/network",
                temp.resolve("x.zip"))).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("422").hasMessageNotContaining(path).hasMessageNotContaining("fixture-only");
    }

    @Test
    void rejectsHugeFilesBeforeCopyingTheirContent() throws Exception {
        try (var out = new java.io.RandomAccessFile(repo.resolve("huge").toFile(), "rw")) {
            out.setLength(ModulePreviewObject.MAX_ARCHIVE_BYTES + 1L);
        }
        ObjectId large = commitTree();
        Path output = temp.resolve("x.zip");
        assertThatThrownBy(() -> ModulePreviewArchive.write(git.getRepository(), large, null, output))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("413");
        assertThat(Files.size(output)).isLessThan(1024L);
    }

    @Test
    void storageAcceptsOnlyTheExactAddressAndNeverAPreviewDeletionPrefix() {
        UUID owner = UUID.randomUUID();
        UUID module = UUID.randomUUID();
        String digest = "b".repeat(64);
        String key = ModulePreviewObject.key(owner, module, digest);
        assertThat(StorageTypeService.requireRegistryKey(key, false)).isEqualTo(key);
        assertThatThrownBy(() -> StorageTypeService.requireRegistryPrefix(key.replace("module.zip", "")))
                .isInstanceOf(IllegalArgumentException.class);
        for (String other : List.of(key + "/x", key.replace(module.toString(), ".."), key.replace(owner.toString(), ""),
                key.replace(digest, "bad"), key.replace("module.zip", "other.zip"))) {
            assertThatThrownBy(() -> StorageTypeService.requireRegistryKey(other, false))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ModulePreviewObject.key(owner, module, digest + "/../" + digest))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
