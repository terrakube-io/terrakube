package io.terrakube.api.plugin.vcs;

/** A safe explanation for callers. Provider error bodies can contain credentials. */
public class OAuthUnavailableException extends RuntimeException {
    private final boolean reconnect;

    public OAuthUnavailableException(boolean reconnect) {
        super(reconnect ? "Reconnect the VCS OAuth connection" : "VCS token temporarily unavailable");
        this.reconnect = reconnect;
    }

    public boolean requiresReconnect() {
        return reconnect;
    }
}
