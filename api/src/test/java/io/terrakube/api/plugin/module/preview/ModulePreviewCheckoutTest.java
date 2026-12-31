package io.terrakube.api.plugin.module.preview;

import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Source;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModulePreviewCheckoutTest {

    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"file:///tmp/repository", "git://github.com/org/project", "http://github.com/org/project",
            "https://user:pass@github.com/org/project", "https://github.com:444/org/project",
            "https://other.example.org/org/project", "ssh://git@example.org/project", "git@github.com:org/project",
            "https://github.com/org/project?token=example", "https://github.com/org/project#ref"})
    void requiresAnApprovedOriginBeforeReadingCredentials(String source) {
        assertThatThrownBy(() -> ModulePreviewCheckout.origin(source, null, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("422").hasMessageNotContaining(source);
    }

    @Test
    void selfHostedConnectionsAndSshMustBeExplicit() {
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITLAB);
        vcs.setEndpoint("https://git.example.org");
        assertThat(ModulePreviewCheckout.origin("https://git.example.org/tooling/vpc", vcs, null).getHost())
                .isEqualTo("git.example.org");
        assertThatThrownBy(() -> ModulePreviewCheckout.origin("https://github.com/tooling/vpc", vcs, null))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(ModulePreviewCheckout.origin("git@git.example.org:tooling/vpc.git", null, new Ssh()).getHost())
                .isEqualTo("git.example.org");
        assertThat(ModulePreviewCheckout.origin("https://github.com/tooling/vpc", null, null).getHost())
                .isEqualTo("github.com");
    }

    @Test
    void usesTheBitbucketTokenUsernameForPrivateRepositories() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.BITBUCKET);
        String remote = "https://bitbucket.org/example/network.git";
        TokenService tokens = mock(TokenService.class);
        when(tokens.currentToken(vcs)).thenReturn("fixture-token");
        var checkout = new ModulePreviewCheckout(tokens, null, null);
        var username = new CredentialItem.Username();
        assertThat(checkout.credentials(remote, vcs).get(new URIish(remote), username)).isTrue();
        assertThat(username.getValue()).isEqualTo("x-token-auth");
        verify(tokens).currentToken(vcs);
    }

    @Test
    void usesAReadOnlyInstallationTokenForGitHub() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(io.terrakube.api.rs.vcs.VcsConnectionType.STANDALONE);
        String remote = "https://github.com/example/network.git";
        TokenService tokens = mock(TokenService.class);
        when(tokens.getReadOnlyRepositoryAccessToken(remote, vcs)).thenReturn("fixture-token");
        var checkout = new ModulePreviewCheckout(tokens, null, null);
        var username = new CredentialItem.Username();
        assertThat(checkout.credentials(remote, vcs).get(new URIish(remote), username)).isTrue();
        assertThat(username.getValue()).isEqualTo("x-access-token");
        verify(tokens).getReadOnlyRepositoryAccessToken(remote, vcs);
    }

    @Test
    void upstreamCredentialErrorsCannotReachTheClient() throws Exception {
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        String remote = "https://github.com/example/network.git";
        var source = new Source(UUID.randomUUID(), UUID.randomUUID(), "org", "network", "aws", remote,
                null, null, vcs, null);
        TokenService tokens = mock(TokenService.class);
        when(tokens.getReadOnlyRepositoryAccessToken(remote, vcs))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "sensitive upstream error"));
        var checkout = new ModulePreviewCheckout(tokens, null, null);
        assertThatThrownBy(() -> checkout.snapshot(source, "main", "a".repeat(40), temp, temp.resolve("module.zip")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503")
                .hasMessageNotContaining("sensitive").hasMessageNotContaining(remote).hasNoCause();
        verify(tokens).getReadOnlyRepositoryAccessToken(remote, vcs);
        assertThat(temp.resolve("module.zip")).doesNotExist();
    }

    @Test
    void pinsOnlyTheReviewedBranchHeadAndDoesNotFetchOtherRefs() throws Exception {
        Path origin = temp.resolve("origin");
        try (Git source = Git.init().setInitialBranch("feature/test").setDirectory(origin.toFile()).call()) {
            ObjectId previous = commit(source, origin, "base");
            source.tag().setName("feature/test").setAnnotated(false).call();
            source.branchCreate().setName("other").call();
            ObjectId reviewed = commit(source, origin, "reviewed");
            String remote = source.getRepository().getDirectory().toURI().toString();
            try (Git scratch = Git.init().setBare(true).setDirectory(temp.resolve("snapshot").toFile()).call()) {
                var fetched = ModulePreviewCheckout.fetch(scratch, scratch.fetch().setRemote(remote),
                        "feature/test", reviewed.name());
                assertThat(fetched).isEqualTo(reviewed);
                assertThat(scratch.getRepository().exactRef("refs/tags/feature/test")).isNull();
                assertThat(scratch.getRepository().exactRef("refs/heads/other")).isNull();
                assertThat(scratch.getRepository().getObjectDatabase().has(previous)).isFalse();
            }
            commit(source, origin, "advanced");
            try (Git scratch = Git.init().setBare(true).setDirectory(temp.resolve("fresh").toFile()).call()) {
                assertThatThrownBy(() -> ModulePreviewCheckout.fetch(scratch, scratch.fetch().setRemote(remote),
                        "feature/test", reviewed.name())).isInstanceOf(ResponseStatusException.class)
                        .hasMessageContaining("409");
            }
        }
    }

    private ObjectId commit(Git repository, Path root, String message) throws Exception {
        Files.writeString(root.resolve("main.tf"), "# " + message);
        repository.add().addFilepattern(".").call();
        return repository.commit().setMessage(message).setAuthor("test", "test@example.org")
                .setCommitter("test", "test@example.org").call().toObjectId();
    }
}
