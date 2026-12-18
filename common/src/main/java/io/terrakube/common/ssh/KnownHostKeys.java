package io.terrakube.common.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;

import org.apache.sshd.client.config.hosts.KnownHostEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;

/**
 * SSH host keys that are trusted without pinning: the keys of the public git services shipped in
 * {@code known_hosts} next to this class, plus an optional known_hosts file the operator mounts.
 * A host listed here is checked against these keys only, so a changed key is refused even if it
 * was pinned before; the file is also the way to trust a rotated key or a self-hosted server.
 */
public final class KnownHostKeys {

    static final String BUILT_IN = "/io/terrakube/common/ssh/known_hosts";
    private static final String REVOKED = "revoked";
    private static final String CERT_AUTHORITY = "cert-authority";

    private record Entry(KnownHostEntry hostEntry, PublicKey key, boolean revoked) {
    }

    private final List<Entry> entries;
    // @cert-authority lines: their hosts count as listed, but no key is accepted for them, since host
    // certificates are not supported. Falling back to a pin would trust a key the operator did not list.
    private final List<KnownHostEntry> certificateAuthorities;

    private KnownHostKeys(List<Entry> entries, List<KnownHostEntry> certificateAuthorities) {
        this.entries = List.copyOf(entries);
        this.certificateAuthorities = List.copyOf(certificateAuthorities);
    }

    /**
     * Loads the built-in keys and, when {@code knownHostsFile} is set, that file. A configured
     * file that cannot be read fails startup instead of silently trusting less than intended.
     */
    public static KnownHostKeys load(String knownHostsFile) {
        List<KnownHostEntry> hostEntries = new ArrayList<>(readBuiltIn());
        if (knownHostsFile != null && !knownHostsFile.isBlank()) {
            Path path = Path.of(knownHostsFile.trim());
            if (!Files.isReadable(path)) {
                throw new IllegalStateException("SSH known_hosts file " + path + " is not readable");
            }
            try {
                hostEntries.addAll(KnownHostEntry.readKnownHostEntries(path));
            } catch (IOException e) {
                throw new IllegalStateException("Could not read SSH known_hosts file " + path, e);
            }
        }
        return of(hostEntries);
    }

    static KnownHostKeys of(List<KnownHostEntry> hostEntries) {
        List<Entry> resolved = new ArrayList<>();
        List<KnownHostEntry> certificateAuthorities = new ArrayList<>();
        for (KnownHostEntry hostEntry : hostEntries) {
            String marker = hostEntry.getMarker();
            if (CERT_AUTHORITY.equals(marker)) {
                certificateAuthorities.add(hostEntry);
                continue;
            }
            if (marker != null && !REVOKED.equals(marker)) {
                throw new IllegalStateException("Unsupported SSH known_hosts marker @" + marker);
            }
            try {
                PublicKey key = hostEntry.getKeyEntry().resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
                resolved.add(new Entry(hostEntry, key, REVOKED.equals(marker)));
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                throw new IllegalStateException("Invalid SSH known_hosts entry: " + hostEntry.getConfigLine(), e);
            }
        }
        return new KnownHostKeys(resolved, certificateAuthorities);
    }

    private static List<KnownHostEntry> readBuiltIn() {
        try (InputStream in = KnownHostKeys.class.getResourceAsStream(BUILT_IN)) {
            if (in == null) {
                throw new IllegalStateException("Built-in SSH known_hosts resource is missing");
            }
            return KnownHostEntry.readKnownHostEntries(in, false);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the built-in SSH known_hosts", e);
        }
    }

    /**
     * Whether a line names this host, so it must offer one of {@link #trustedKeys} and is never
     * pinned. A host named only by an {@code @cert-authority} line is listed with no trusted key.
     */
    public boolean isListed(String host, int port) {
        return !trustedKeys(host, port).isEmpty()
                || certificateAuthorities.stream().anyMatch(entry -> entry.isHostMatch(host, port));
    }

    /** The keys trusted for this host, or an empty list when the host is not listed. */
    public List<PublicKey> trustedKeys(String host, int port) {
        return entries.stream()
                .filter(entry -> !entry.revoked() && entry.hostEntry().isHostMatch(host, port))
                .map(Entry::key)
                .toList();
    }

    /** Whether a {@code @revoked} line names this key for this host (or for every host). */
    public boolean isRevoked(String host, int port, PublicKey key) {
        return entries.stream()
                .anyMatch(entry -> entry.revoked()
                        && entry.hostEntry().isHostMatch(host, port)
                        && KeyUtils.compareKeys(entry.key(), key));
    }
}
