package io.terrakube.common.ssh;

import java.util.Optional;

/**
 * SSH host keys pinned on first use, shared by the services that clone over SSH. Hosts are named
 * like known_hosts does: {@code host} for port 22, {@code [host]:port} otherwise. Keys are in
 * OpenSSH public key form ({@code ssh-ed25519 AAAA...}).
 */
public interface SshHostKeyPins {

    /** The key pinned for this host, if any. */
    Optional<String> find(String host);

    /** Whether this store may pin a host it has not seen. A read-only store never trusts a new host. */
    boolean canPin();

    /**
     * Pins {@code key} for {@code host} unless a key is already pinned, atomically, and returns the
     * key that is pinned afterwards: {@code key} itself, or the one another clone pinned first.
     */
    String pinIfAbsent(String host, String key);
}
