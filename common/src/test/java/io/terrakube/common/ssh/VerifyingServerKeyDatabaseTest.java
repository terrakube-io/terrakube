package io.terrakube.common.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.sshd.client.config.hosts.KnownHostEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifyingServerKeyDatabaseTest {

    private static final String SELF_HOSTED = "git.example.com";

    /** In-memory pin store; read-only when {@code writable} is false. */
    static final class MemoryPins implements SshHostKeyPins {
        final Map<String, String> pins = new ConcurrentHashMap<>();
        private final boolean writable;

        MemoryPins(boolean writable) {
            this.writable = writable;
        }

        @Override
        public Optional<String> find(String host) {
            return Optional.ofNullable(pins.get(host));
        }

        @Override
        public boolean canPin() {
            return writable;
        }

        @Override
        public String pinIfAbsent(String host, String key) {
            pins.putIfAbsent(host, key);
            return pins.get(host);
        }
    }

    // ECDSA because sshd encodes JDK EC keys natively; the ed25519 path is covered by GitHub's
    // built-in key, which sshd decodes through Bouncy Castle just as it does for a live server.
    private static PublicKey newKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        return generator.generateKeyPair().getPublic();
    }

    private static PublicKey builtInGitHubKey() throws Exception {
        try (InputStream in = KnownHostKeys.class.getResourceAsStream(KnownHostKeys.BUILT_IN)) {
            KnownHostEntry github = KnownHostEntry.readKnownHostEntries(in, false).stream()
                    .filter(entry -> entry.isHostMatch("github.com", 22))
                    .findFirst().orElseThrow();
            return github.getKeyEntry().resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
        }
    }

    private static KnownHostKeys builtInAnd(String... lines) {
        List<KnownHostEntry> entries = new java.util.ArrayList<>();
        try (InputStream in = KnownHostKeys.class.getResourceAsStream(KnownHostKeys.BUILT_IN)) {
            entries.addAll(KnownHostEntry.readKnownHostEntries(in, false));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        for (String line : lines) {
            entries.add(KnownHostEntry.parseKnownHostEntry(line));
        }
        return KnownHostKeys.of(entries);
    }

    private static boolean accept(VerifyingServerKeyDatabase database, String connectAddress, PublicKey key) {
        return database.accept(connectAddress, null, key, null, null);
    }

    @Test
    void parsesTheConnectAddressLikeKnownHosts() {
        assertThat(VerifyingServerKeyDatabase.parse("GitHub.com").pattern()).isEqualTo("github.com");
        assertThat(VerifyingServerKeyDatabase.parse("[git.example.com]:2222"))
                .isEqualTo(new VerifyingServerKeyDatabase.HostAndPort("git.example.com", 2222));
        assertThat(VerifyingServerKeyDatabase.parse("[git.example.com]:2222").pattern())
                .isEqualTo("[git.example.com]:2222");
    }

    @Test
    void aPublicGitServiceMustOfferItsPublishedKey() throws Exception {
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(""), pins, true);

        assertThat(accept(database, "github.com", builtInGitHubKey())).isTrue();
        assertThat(accept(database, "github.com", newKey())).isFalse();
        // A listed host is never pinned, so an impostor cannot become trusted that way.
        assertThat(pins.pins).isEmpty();
    }

    @Test
    void anUnknownHostIsPinnedOnFirstUseAndAChangedKeyIsRefused() throws Exception {
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(""), pins, true);
        PublicKey original = newKey();

        assertThat(accept(database, SELF_HOSTED, original)).isTrue();
        assertThat(pins.pins).containsEntry(SELF_HOSTED, PublicKeyEntry.toString(original));
        assertThat(accept(database, SELF_HOSTED, original)).isTrue();
        assertThat(accept(database, SELF_HOSTED, newKey())).isFalse();
        assertThat(database.lookup(SELF_HOSTED, null, null)).containsExactly(original);
    }

    @Test
    void aNonDefaultPortIsItsOwnHost() throws Exception {
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(""), pins, true);

        assertThat(accept(database, SELF_HOSTED, newKey())).isTrue();
        assertThat(accept(database, "[git.example.com]:2222", newKey())).isTrue();
        assertThat(pins.pins).containsOnlyKeys(SELF_HOSTED, "[git.example.com]:2222");
    }

    @Test
    void aReadOnlyStoreRefusesAnUnknownHostButTrustsAPinnedOne() throws Exception {
        MemoryPins pins = new MemoryPins(false);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(""), pins, true);
        PublicKey pinnedByTheApi = newKey();

        assertThat(accept(database, SELF_HOSTED, pinnedByTheApi)).isFalse();
        assertThat(pins.pins).isEmpty();

        pins.pins.put(SELF_HOSTED, PublicKeyEntry.toString(pinnedByTheApi));
        assertThat(accept(database, SELF_HOSTED, pinnedByTheApi)).isTrue();
        assertThat(accept(database, SELF_HOSTED, newKey())).isFalse();
    }

    @Test
    void theKnownHostsFileWinsOverAPinSoARotatedKeyCanBeTrusted(@TempDir Path dir) throws Exception {
        MemoryPins pins = new MemoryPins(true);
        PublicKey old = newKey();
        PublicKey rotated = newKey();
        pins.pins.put(SELF_HOSTED, PublicKeyEntry.toString(old));
        Path knownHosts = dir.resolve("known_hosts");
        Files.writeString(knownHosts, SELF_HOSTED + " " + PublicKeyEntry.toString(rotated) + "\n");

        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(knownHosts.toString()), pins, true);

        assertThat(accept(database, SELF_HOSTED, rotated)).isTrue();
        assertThat(accept(database, SELF_HOSTED, old)).isFalse();
    }

    @Test
    void aRevokedKeyIsRefusedEvenWhenPinned() throws Exception {
        PublicKey revoked = newKey();
        MemoryPins pins = new MemoryPins(true);
        pins.pins.put(SELF_HOSTED, PublicKeyEntry.toString(revoked));
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                builtInAnd("@revoked * " + PublicKeyEntry.toString(revoked)), pins, true);

        assertThat(accept(database, SELF_HOSTED, revoked)).isFalse();
    }

    @Test
    void anUnreachablePinStoreRefusesTheConnection() throws Exception {
        SshHostKeyPins broken = new SshHostKeyPins() {
            @Override
            public Optional<String> find(String host) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public boolean canPin() {
                return true;
            }

            @Override
            public String pinIfAbsent(String host, String key) {
                throw new IllegalStateException("redis down");
            }
        };
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(""), broken, true);

        assertThat(accept(database, SELF_HOSTED, newKey())).isFalse();
        assertThat(database.lookup(SELF_HOSTED, null, null)).isEmpty();
        // Hosts with built-in keys do not need the store.
        assertThat(accept(database, "github.com", builtInGitHubKey())).isTrue();
    }

    @Test
    void verificationCanBeTurnedOff() throws Exception {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(""), new MemoryPins(false), false);

        assertThat(accept(database, "github.com", newKey())).isTrue();
    }

    @Test
    void anUnreadableKnownHostsFileFailsStartup(@TempDir Path dir) {
        assertThatThrownBy(() -> KnownHostKeys.load(dir.resolve("missing").toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not readable");
    }

    @Test
    void everyBuiltInHostIsListed() {
        KnownHostKeys keys = KnownHostKeys.load(null);
        for (String host : List.of("github.com", "gitlab.com", "bitbucket.org", "ssh.bitbucket.org",
                "ssh.dev.azure.com", "vs-ssh.visualstudio.com")) {
            assertThat(keys.trustedKeys(host, 22)).as(host).isNotEmpty();
        }
        assertThat(keys.trustedKeys(SELF_HOSTED, 22)).isEmpty();
    }

    @Test
    void aHostNamedOnlyByACertificateAuthorityIsRefusedNotPinned() throws Exception {
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                builtInAnd("@cert-authority *.corp.example " + PublicKeyEntry.toString(newKey())), pins, true);

        assertThat(accept(database, "git.corp.example", newKey())).isFalse();
        assertThat(pins.pins).isEmpty();
    }

    @Test
    void aHashedKnownHostsLineIsMatched() throws Exception {
        PublicKey key = newKey();
        byte[] salt = new byte[20];
        new java.security.SecureRandom().nextBytes(salt);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
        mac.init(new javax.crypto.spec.SecretKeySpec(salt, "HmacSHA1"));
        byte[] hashed = mac.doFinal(SELF_HOSTED.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.Base64.Encoder base64 = java.util.Base64.getEncoder();
        String line = "|1|" + base64.encodeToString(salt) + "|" + base64.encodeToString(hashed) + " "
                + PublicKeyEntry.toString(key);
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(builtInAnd(line), pins, true);

        assertThat(accept(database, SELF_HOSTED, key)).isTrue();
        assertThat(accept(database, SELF_HOSTED, newKey())).isFalse();
        assertThat(pins.pins).isEmpty();
    }

    @Test
    void aTrailingDotAndTheSshOver443EndpointsUseTheBuiltInKeys() throws Exception {
        MemoryPins pins = new MemoryPins(true);
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(null), pins, true);

        assertThat(VerifyingServerKeyDatabase.parse("github.com.").host()).isEqualTo("github.com");
        assertThat(accept(database, "github.com.", builtInGitHubKey())).isTrue();
        assertThat(accept(database, "[ssh.github.com]:443", builtInGitHubKey())).isTrue();
        assertThat(accept(database, "[ssh.github.com]:443", newKey())).isFalse();
        assertThat(pins.pins).isEmpty();
    }

    @Test
    void installsTheCheckAsTheJGitDefault() throws Exception {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(null), new MemoryPins(false), true);

        JGitSshDefaults.install(database);

        assertThat(org.eclipse.jgit.transport.SshSessionFactory.getInstance())
                .isInstanceOf(org.eclipse.jgit.transport.sshd.SshdSessionFactory.class);
    }
}
