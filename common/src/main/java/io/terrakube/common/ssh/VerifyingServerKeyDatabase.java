package io.terrakube.common.ssh;

import java.net.InetSocketAddress;
import java.security.PublicKey;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks the host key of every git-over-SSH connection (GHSA-rm8m-crfj-q73q). In order:
 * <ol>
 * <li>a key revoked in known_hosts is refused;</li>
 * <li>a host listed in the built-in keys or the operator's known_hosts file must offer one of
 * those keys;</li>
 * <li>any other host must offer the key pinned for it;</li>
 * <li>a host with no pin is pinned on first use when the store allows it, refused otherwise.</li>
 * </ol>
 * Anything unexpected, such as the pin store being unreachable, refuses the connection.
 */
public class VerifyingServerKeyDatabase implements ServerKeyDatabase {

    private static final Logger log = LoggerFactory.getLogger(VerifyingServerKeyDatabase.class);
    private static final int DEFAULT_SSH_PORT = 22;

    private final KnownHostKeys knownHostKeys;
    private final SshHostKeyPins pins;
    private final boolean enabled;

    public VerifyingServerKeyDatabase(KnownHostKeys knownHostKeys, SshHostKeyPins pins, boolean enabled) {
        this.knownHostKeys = knownHostKeys;
        this.pins = pins;
        this.enabled = enabled;
        if (!enabled) {
            log.warn("SSH host key verification is disabled: git clones over SSH accept any host key");
        }
    }

    record HostAndPort(String host, int port) {

        /** {@code host} for port 22, {@code [host]:port} otherwise, as in known_hosts. */
        String pattern() {
            return port == DEFAULT_SSH_PORT ? host : "[" + host + "]:" + port;
        }
    }

    /** Parses the connect address JGit passes: {@code host} or {@code [host]:port}. */
    static HostAndPort parse(String connectAddress) {
        String address = connectAddress.trim();
        if (address.startsWith("[")) {
            int close = address.indexOf("]:");
            if (close > 1) {
                return new HostAndPort(normalize(address.substring(1, close)),
                        Integer.parseInt(address.substring(close + 2)));
            }
        }
        return new HostAndPort(normalize(address), DEFAULT_SSH_PORT);
    }

    // "github.com." is github.com, so it must not be treated as an unknown host and pinned.
    private static String normalize(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.length() > 1 && lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    @Override
    public List<PublicKey> lookup(String connectAddress, InetSocketAddress remoteAddress, Configuration config) {
        try {
            HostAndPort target = parse(connectAddress);
            List<PublicKey> trusted = knownHostKeys.trustedKeys(target.host(), target.port());
            if (!trusted.isEmpty()) {
                return trusted;
            }
            Optional<String> pinned = pins.find(target.pattern());
            if (pinned.isPresent()) {
                return List.of(toPublicKey(pinned.get()));
            }
        } catch (Exception e) {
            // Only a hint for the key algorithm order; accept() makes the decision.
            log.debug("Could not look up SSH host keys for {}: {}", connectAddress, e.getMessage());
        }
        return List.of();
    }

    @Override
    public boolean accept(String connectAddress, InetSocketAddress remoteAddress, PublicKey serverKey,
            Configuration config, CredentialsProvider provider) {
        if (!enabled) {
            return true;
        }
        try {
            return verify(parse(connectAddress), serverKey);
        } catch (Exception e) {
            log.error("Refusing SSH host {}: could not verify its host key: {}", connectAddress, e.getMessage());
            return false;
        }
    }

    private boolean verify(HostAndPort target, PublicKey serverKey) {
        String host = target.pattern();
        String fingerprint = KeyUtils.getFingerPrint(serverKey);
        if (knownHostKeys.isRevoked(target.host(), target.port(), serverKey)) {
            log.error("Refusing SSH host {}: its host key {} is revoked in known_hosts", host, fingerprint);
            return false;
        }
        if (knownHostKeys.isListed(target.host(), target.port())) {
            List<PublicKey> trusted = knownHostKeys.trustedKeys(target.host(), target.port());
            if (trusted.stream().anyMatch(key -> KeyUtils.compareKeys(key, serverKey))) {
                return true;
            }
            log.error("Refusing SSH host {}: host key {} is not one known_hosts lists for it "
                    + "(@cert-authority lines are not supported)", host, fingerprint);
            return false;
        }
        String offered = PublicKeyEntry.toString(serverKey);
        Optional<String> pinned = pins.find(host);
        if (pinned.isPresent()) {
            if (pinned.get().equals(offered)) {
                return true;
            }
            log.error("Refusing SSH host {}: host key changed to {}. If the server rotated its key, add the "
                    + "new key to the known_hosts file (TerrakubeSshKnownHostsFile) or delete field '{}' "
                    + "from Redis hash '{}'", host, fingerprint, host, RedisSshHostKeyPins.KEY);
            return false;
        }
        if (!pins.canPin()) {
            log.error("Refusing SSH host {}: host key {} is unknown. Add it to the known_hosts file "
                    + "(TerrakubeSshKnownHostsFile)", host, fingerprint);
            return false;
        }
        String nowPinned = pins.pinIfAbsent(host, offered);
        if (offered.equals(nowPinned)) {
            log.warn("Pinned SSH host key {} for {} on first use", fingerprint, host);
            return true;
        }
        log.error("Refusing SSH host {}: another clone pinned a different host key than {}", host, fingerprint);
        return false;
    }

    private static PublicKey toPublicKey(String openSshKey) throws Exception {
        return AuthorizedKeyEntry.parseAuthorizedKeyEntry(openSshKey)
                .resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
    }
}
