package io.terrakube.api.plugin.vcs;

import io.terrakube.api.rs.vcs.Vcs;

/** Resolves the credential for an outbound request, including recovery of expired OAuth tokens. */
@FunctionalInterface
public interface OAuthTokenReader {
    String accessToken(Vcs vcs);
}
