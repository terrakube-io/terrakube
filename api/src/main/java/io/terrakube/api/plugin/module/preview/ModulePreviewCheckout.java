package io.terrakube.api.plugin.module.preview;

import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Source;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.vcs.VcsGitSourceValidator;
import lombok.RequiredArgsConstructor;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.SubmoduleConfig.FetchRecurseSubmodulesMode;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

@Component
@RequiredArgsConstructor
class ModulePreviewCheckout {

    private static final int TIMEOUT_SECONDS = 30;
    private final TokenService tokens;
    private final AzDevOpsTokenService azure;
    private final ServerKeyDatabase hostKeys;

    /** Only the module's saved origin can be contacted. The request never contains a URL or credentials. */
    String snapshot(Source source, String branch, String commit, Path work, Path archive) throws IOException, GitAPIException {
        URIish origin = origin(source.source(), source.vcs(), source.ssh());
        try (Git git = Git.init().setBare(true).setDirectory(work.resolve("git").toFile()).call()) {
            // No work tree, submodule recursion, hook execution or redirection of a credentialed request.
            var config = git.getRepository().getConfig();
            config.setString("http", null, "followRedirects", "false");
            config.setBoolean("http", null, "sslVerify", true);
            config.setInt("gc", null, "auto", 0);
            config.setString("core", null, "hooksPath", Files.createDirectory(work.resolve("no-hooks")).toString());

            FetchCommand command = git.fetch().setRemote(source.source());
            ObjectId head;
            if ("https".equals(origin.getScheme())) {
                command.setTransportConfigCallback(transport -> {
                    if (!(transport instanceof TransportHttp) || !origin.equals(transport.getURI())) {
                        throw invalidOrigin();
                    }
                });
                var credentials = credentials(source.source(), source.vcs());
                try {
                    head = fetch(git, command.setCredentialsProvider(credentials), branch, commit);
                } finally {
                    if (credentials != null) {
                        credentials.clear();
                    }
                }
            } else {
                head = fetchSsh(git, command, origin, source.ssh(), work, branch, commit);
            }
            return ModulePreviewArchive.write(git.getRepository(), head, source.folder(), archive);
        }
    }

    static ObjectId fetch(Git git, FetchCommand command, String branch, String commit) throws IOException, GitAPIException {
        String ref = "refs/heads/" + branch;
        if (!Repository.isValidRefName(ref)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid branch name.");
        }
        String target = "refs/terrakube/preview";
        var result = command.setRefSpecs(ref + ":" + target)
                .setRecurseSubmodules(FetchRecurseSubmodulesMode.NO)
                .setTagOpt(TagOpt.NO_TAGS)
                // A shallow fetch intentionally omits parents. JGit's complete-graph check would
                // reject any non-root commit. We parse the pinned commit and read every exported blob.
                .setDepth(1)
                .setTimeout(TIMEOUT_SECONDS)
                .call();
        var advertised = result.getAdvertisedRef(ref);
        var fetched = git.getRepository().exactRef(target);
        if (advertised == null || advertised.isSymbolic() || fetched == null || fetched.isSymbolic()
                || !ObjectId.fromString(commit).equals(advertised.getObjectId())
                || !advertised.getObjectId().equals(fetched.getObjectId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The branch no longer matches the reviewed commit.");
        }
        return fetched.getObjectId();
    }

    static URIish origin(String source, Vcs vcs, Ssh ssh) {
        try {
            URIish remote = new URIish(source);
            if (!remote.isRemote() || remote.getPass() != null || remote.getPath() == null
                    || remote.getPath().isBlank() || source.contains("\\") || source.contains("?")
                    || source.contains("#") || source.chars().anyMatch(Character::isISOControl)) {
                throw invalidOrigin();
            }
            if ("https".equals(remote.getScheme()) && URI.create(source).getRawUserInfo() == null) {
                boolean allowed = vcs != null ? VcsApiUrlValidator.isAllowedGitSource(vcs, source)
                        : List.of("GITHUB", "GITLAB", "BITBUCKET", "AZURE_DEVOPS").stream()
                                .anyMatch(type -> VcsGitSourceValidator.isAllowedGitSource(type, null, null, source));
                if (allowed) {
                    return remote;
                }
            }
            // Allow the usual git@host:path form as well as ssh:// URLs with an explicit key.
            if ((remote.getScheme() == null || "ssh".equals(remote.getScheme())) && ssh != null && vcs == null
                    && remote.getUser() != null && !remote.getUser().isBlank()) {
                return remote;
            }
        } catch (java.net.URISyntaxException | IllegalArgumentException | NullPointerException _) {
            throw invalidOrigin();
        }
        throw invalidOrigin();
    }

    UsernamePasswordCredentialsProvider credentials(String source, Vcs vcs) {
        if (vcs == null || vcs.getVcsType() == VcsType.PUBLIC) {
            return null;
        }
        String token;
        try {
            token = switch (vcs.getVcsType()) {
                case GITHUB -> tokens.getReadOnlyRepositoryAccessToken(source, vcs);
                case GITLAB, BITBUCKET, AZURE_DEVOPS -> tokens.currentToken(vcs);
                case AZURE_SP_MI -> azure.getAzureDefaultToken();
                default -> null;
            };
        } catch (Exception _) {
            // Upstream response bodies can contain credentials. Never propagate them to the caller.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Repository credentials are unavailable.");
        }
        if (token == null || token.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Repository credentials are unavailable.");
        }
        if (vcs.getVcsType() == VcsType.GITHUB && vcs.getConnectionType() == VcsConnectionType.OAUTH) {
            return new UsernamePasswordCredentialsProvider(token, "");
        }
        String username = switch (vcs.getVcsType()) {
            case GITHUB -> "x-access-token";
            case BITBUCKET -> "x-token-auth";
            case GITLAB -> "oauth2";
            default -> "dummy";
        };
        return new UsernamePasswordCredentialsProvider(username, token);
    }

    private ObjectId fetchSsh(Git git, FetchCommand command, URIish origin, Ssh ssh, Path work,
                              String branch, String commit) throws IOException, GitAPIException {
        if (hostKeys == null || ssh.getSshType() == null || ssh.getPrivateKey() == null || ssh.getPrivateKey().isBlank()) {
            throw invalidOrigin();
        }
        Path directory = Files.createDirectory(work.resolve("ssh"));
        Path identity = Files.createTempFile(directory, "identity-", ".key",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.writeString(identity, ssh.getPrivateKey());
            try (SshdSessionFactory session = JGitSshDefaults.builder(hostKeys)
                    .setSshDirectory(directory.toFile())
                    .setDefaultIdentities(ignored -> List.of(identity))
                    .setPreferredAuthentications("publickey")
                    .setConnectorFactory(null)
                    .build(new JGitKeyCache())) {
                command.setTransportConfigCallback(transport -> {
                    if (!(transport instanceof SshTransport remote) || !origin.equals(transport.getURI())) {
                        throw invalidOrigin();
                    }
                    remote.setSshSessionFactory(session);
                    remote.setTimeout(TIMEOUT_SECONDS);
                });
                return fetch(git, command, branch, commit);
            }
        } finally {
            // The identity must be gone before zipping the module or waiting for object storage.
            Files.deleteIfExists(identity);
        }
    }

    private static ResponseStatusException invalidOrigin() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                "Use a supported HTTPS repository or an SSH repository with a configured key.");
    }
}
