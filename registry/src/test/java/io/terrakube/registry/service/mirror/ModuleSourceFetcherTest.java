package io.terrakube.registry.service.mirror;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModuleSourceFetcherTest {

    private static final URI DOWNLOAD = URI.create("https://registry.example.com/v1/modules/acme/net/aws/1.0.0/download");
    private static final long CAP = 10L * 1024 * 1024;

    @TempDir
    Path temp;

    private static ModuleSourceFetcher.Source parse(String location) {
        return ModuleSourceFetcher.parse(location, DOWNLOAD);
    }

    private ModuleSourceFetcher fetcher() {
        MirrorProperties properties = new MirrorProperties();
        return new ModuleSourceFetcher(new MirrorDownloadGuard(MirrorDownloadGuardTest.localhostIsPublic(), true,
                Duration.ofSeconds(10)), properties);
    }

    private static List<String> entries(Path zip) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    @Test
    void parsesGitSourcesOfAnyHost() {
        assertThat(parse("git::https://github.com/cloudposse/terraform-null-label?ref=488ab91e"))
                .isEqualTo(new ModuleSourceFetcher.Source(ModuleSourceFetcher.Kind.GITHUB,
                        URI.create("https://github.com/cloudposse/terraform-null-label"), "488ab91e", null, ""));
        assertThat(parse("git::https://github.com/terraform-aws-modules/terraform-aws-iam.git//modules/role?ref=v6.12.0"))
                .isEqualTo(new ModuleSourceFetcher.Source(ModuleSourceFetcher.Kind.GITHUB,
                        URI.create("https://github.com/terraform-aws-modules/terraform-aws-iam"), "v6.12.0", null, "modules/role"));
        assertThat(parse("github.com/acme/mod"))
                .extracting(ModuleSourceFetcher.Source::kind, ModuleSourceFetcher.Source::ref)
                .containsExactly(ModuleSourceFetcher.Kind.GITHUB, "HEAD");
        assertThat(parse("git::https://gitlab.com/acme/group/mod.git//sub?ref=v1&depth=1"))
                .isEqualTo(new ModuleSourceFetcher.Source(ModuleSourceFetcher.Kind.GIT,
                        URI.create("https://gitlab.com/acme/group/mod.git"), "v1", null, "sub"));
        assertThat(parse("bitbucket.org/acme/mod?ref=v2").kind()).isEqualTo(ModuleSourceFetcher.Kind.GIT);
    }

    @Test
    void parsesHttpsArchives() {
        assertThat(parse("https://example.com/mods/net-1.0.0.tar.gz//aws"))
                .isEqualTo(new ModuleSourceFetcher.Source(ModuleSourceFetcher.Kind.ARCHIVE,
                        URI.create("https://example.com/mods/net-1.0.0.tar.gz"), null, "tar.gz", "aws"));
        assertThat(parse("https://example.com/get?id=7&archive=zip&sig=a%2Fb"))
                .isEqualTo(new ModuleSourceFetcher.Source(ModuleSourceFetcher.Kind.ARCHIVE,
                        URI.create("https://example.com/get?id=7&sig=a%2Fb"), null, "zip", ""));
        // Relative to the upstream's download URL, as the registry protocol allows.
        assertThat(parse("/files/net.zip").url()).isEqualTo(URI.create("https://registry.example.com/files/net.zip"));
    }

    @Test
    void refusesSourcesThatNeedCredentialsOrLeaveThePackage() {
        for (String location : List.of(
                "git::ssh://git@github.com/acme/mod.git",
                "git@github.com:acme/mod.git",
                "s3::https://s3.amazonaws.com/bucket/mod.zip",
                "gcs::https://www.googleapis.com/storage/v1/bucket/mod.zip",
                "hg::https://example.com/repo",
                "git::https://user:secret@example.com/repo.git",
                "git::https://example.com/repo.git?sshkey=abc",
                "git::https://example.com/repo.git?ref=--upload-pack=x",
                "git::https://example.com/repo.git//../escape?ref=v1",
                "https://example.com/not-an-archive",
                "https://example.com/mod.zip?archive=rar",
                "ftp://example.com/mod.zip",
                "git::./local/path",
                "./relative/but/not-an-archive")) {
            assertThatThrownBy(() -> parse(location)).as(location)
                    .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("Unsupported module source");
        }
    }

    private RevCommit commitRepository(Path dir) throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call()) {
            Files.createDirectories(dir.resolve("modules/role"));
            Files.writeString(dir.resolve("main.tf"), "# root");
            Files.writeString(dir.resolve("modules/role/main.tf"), "# role");
            git.add().addFilepattern(".").call();
            RevCommit first = git.commit().setMessage("v1").setSign(false).setAuthor("t", "t@example.com")
                    .setCommitter("t", "t@example.com").call();
            git.tag().setName("v1.0.0").setAnnotated(true).setMessage("v1").setSigned(false).call();
            Files.writeString(dir.resolve("later.tf"), "# later");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("later").setSign(false).setAuthor("t", "t@example.com")
                    .setCommitter("t", "t@example.com").call();
            return first;
        }
    }

    @Test
    void gitSourcesAreFetchedByTagBranchOrCommit() throws Exception {
        Path repo = temp.resolve("origin");
        RevCommit tagged = commitRepository(repo);
        String url = repo.toUri().toString();

        Path byTag = temp.resolve("tag.zip");
        fetcher().zipFromGit(url, "v1.0.0", temp.resolve("w1"), byTag, "modules/role", CAP);
        assertThat(entries(byTag)).containsExactlyInAnyOrder("main.tf", "modules/role/main.tf");

        Path byCommit = temp.resolve("commit.zip");
        fetcher().zipFromGit(url, tagged.name(), temp.resolve("w2"), byCommit, "", CAP);
        assertThat(entries(byCommit)).containsExactlyInAnyOrder("main.tf", "modules/role/main.tf");

        Path byBranch = temp.resolve("branch.zip");
        fetcher().zipFromGit(url, "main", temp.resolve("w3"), byBranch, "", CAP);
        assertThat(entries(byBranch)).contains("later.tf");
    }

    @Test
    void gitRefusesUnknownRefsMissingSubdirsAndOversizedTrees() throws Exception {
        Path repo = temp.resolve("origin");
        commitRepository(repo);
        String url = repo.toUri().toString();

        assertThatThrownBy(() -> fetcher().zipFromGit(url, "v9", temp.resolve("w1"), temp.resolve("a.zip"), "", CAP))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("is not in");
        assertThatThrownBy(() -> fetcher().zipFromGit(url, "v1.0.0", temp.resolve("w2"), temp.resolve("b.zip"), "nope", CAP))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("not in the source");
        assertThatThrownBy(() -> fetcher().zipFromGit(url, "v1.0.0", temp.resolve("w3"), temp.resolve("c.zip"), "", 5))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("larger than");
    }

    @Test
    void gitRefusesSymbolicLinks() throws Exception {
        Path repo = temp.resolve("origin");
        try (Git git = Git.init().setDirectory(repo.toFile()).call()) {
            Files.writeString(repo.resolve("main.tf"), "# root");
            Files.createSymbolicLink(repo.resolve("link.tf"), Path.of("/etc/passwd"));
            git.add().addFilepattern(".").call();
            git.commit().setMessage("c").setSign(false).setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
            git.tag().setName("v1").setAnnotated(false).call();
        }
        assertThatThrownBy(() -> fetcher().zipFromGit(repo.toUri().toString(), "v1", temp.resolve("w"), temp.resolve("a.zip"), "", CAP))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("symbolic link");
    }

    private Path tarGz(String... entries) throws IOException {
        Path archive = temp.resolve("module.tar.gz");
        try (OutputStream file = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(file);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
            for (String name : entries) {
                if (name.startsWith("link:")) {
                    TarArchiveEntry link = new TarArchiveEntry(name.substring(5), TarArchiveEntry.LF_SYMLINK);
                    link.setLinkName("/etc/passwd");
                    tar.putArchiveEntry(link);
                    tar.closeArchiveEntry();
                    continue;
                }
                byte[] content = ("# " + name).getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(name, true);
                entry.setSize(content.length);
                tar.putArchiveEntry(entry);
                new ByteArrayInputStream(content).transferTo(tar);
                tar.closeArchiveEntry();
            }
        }
        return archive;
    }

    @Test
    void tarArchivesAreRepackedAsTheyAre() throws Exception {
        Path target = temp.resolve("out.zip");
        ModuleSourceFetcher.repackTar(tarGz("./main.tf", "aws/main.tf"), "tar.gz", target, "aws", CAP);
        assertThat(entries(target)).containsExactly("main.tf", "aws/main.tf");
    }

    @Test
    void tarArchivesWithLinksOrEscapesAreRefused() throws Exception {
        assertThatThrownBy(() -> ModuleSourceFetcher.repackTar(tarGz("main.tf", "link:evil.tf"), "tar.gz",
                temp.resolve("a.zip"), "", CAP)).isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("link");
        assertThatThrownBy(() -> ModuleSourceFetcher.repackTar(tarGz("main.tf", "../evil.tf"), "tar.gz",
                temp.resolve("b.zip"), "", CAP)).isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("escapes");
        assertThatThrownBy(() -> ModuleSourceFetcher.repackTar(tarGz("/etc/evil.tf"), "tar.gz",
                temp.resolve("c.zip"), "", CAP)).isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("absolute");
    }

    @Test
    void extractedSizeIsCapped() throws Exception {
        assertThatThrownBy(() -> ModuleSourceFetcher.repackTar(tarGz("main.tf"), "tar.gz", temp.resolve("a.zip"), "", 3))
                .isInstanceOf(MirrorUpstreamException.class).hasMessageContaining("size cap");
    }
}
