package io.terrakube.api.plugin.vcs;

import io.terrakube.api.rs.vcs.Vcs;

/** Reads the stored credential for an outbound request without initiating renewal. */
@FunctionalInterface
public interface OAuthTokenReader {
    String accessToken(Vcs vcs);
}
