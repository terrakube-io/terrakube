package io.terrakube.common.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;

class RedisSshHostKeyPinsTest {

    private static final String HOST = "git.example.com";
    private static final String KEY = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBPIQmuzMBuKdWeF4+a2sjSSpBK0iqitSQ+5BM9KhpexuGt20JpTVM7u5BDZngncgrqDMbWdxMWWOGtZ9UgbqgZE=";

    /** A Redis hash backed by a map. */
    @SuppressWarnings("unchecked")
    private static HashOperations<String, String, String> hash(Map<String, String> fields) {
        HashOperations<String, String, String> hash = mock(HashOperations.class);
        when(hash.get(eq(RedisSshHostKeyPins.KEY), anyString())).thenAnswer(i -> fields.get(i.<String>getArgument(1)));
        when(hash.hasKey(eq(RedisSshHostKeyPins.KEY), any())).thenAnswer(i -> fields.containsKey(i.<String>getArgument(1)));
        when(hash.size(RedisSshHostKeyPins.KEY)).thenAnswer(i -> (long) fields.size());
        when(hash.putIfAbsent(eq(RedisSshHostKeyPins.KEY), anyString(), anyString()))
                .thenAnswer(i -> fields.putIfAbsent(i.getArgument(1), i.getArgument(2)) == null);
        return hash;
    }

    @Test
    void aPinIsStoredWithATagAndReadBack() {
        Map<String, String> fields = new ConcurrentHashMap<>();
        RedisSshHostKeyPins pins = new RedisSshHostKeyPins(hash(fields), "internal-secret");

        assertThat(pins.canPin()).isTrue();
        assertThat(pins.pinIfAbsent(HOST, KEY)).isEqualTo(KEY);
        assertThat(fields.get(HOST)).startsWith(KEY + " ").isNotEqualTo(KEY);
        assertThat(pins.find(HOST)).contains(KEY);
        assertThat(pins.find("other.example.com")).isEmpty();
    }

    @Test
    void aPinPlantedWithoutTheSecretIsNotTrusted() throws Exception {
        Map<String, String> fields = new ConcurrentHashMap<>();
        RedisSshHostKeyPins pins = new RedisSshHostKeyPins(hash(fields), "internal-secret");
        RedisSshHostKeyPins attacker = new RedisSshHostKeyPins(hash(fields), "guessed-secret");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        PublicKey attackerKey = generator.generateKeyPair().getPublic();
        String attackerOpenSsh = PublicKeyEntry.toString(attackerKey);

        fields.put(HOST, attackerOpenSsh);
        assertThatThrownBy(() -> pins.find(HOST)).hasMessageContaining("not authentic");

        fields.clear();
        attacker.pinIfAbsent(HOST, attackerOpenSsh);
        assertThatThrownBy(() -> pins.find(HOST)).hasMessageContaining("not authentic");

        // The host key check turns that into a refusal, not a pin.
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(null), pins, true);
        assertThat(database.accept(HOST, null, attackerKey, null, null)).isFalse();
    }

    @Test
    void withoutAnInternalSecretNothingIsPinnedOrTrusted() {
        Map<String, String> fields = new ConcurrentHashMap<>();
        new RedisSshHostKeyPins(hash(fields), "internal-secret").pinIfAbsent(HOST, KEY);
        RedisSshHostKeyPins pins = new RedisSshHostKeyPins(hash(fields), " ");

        assertThat(pins.canPin()).isFalse();
        assertThatThrownBy(() -> pins.pinIfAbsent("new.example.com", KEY)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> pins.find(HOST)).hasMessageContaining("not authentic");
    }

    @Test
    void theNumberOfPinsIsBounded() {
        Map<String, String> fields = new ConcurrentHashMap<>();
        RedisSshHostKeyPins pins = new RedisSshHostKeyPins(hash(fields), "internal-secret");
        pins.pinIfAbsent(HOST, KEY);
        for (int i = 1; i < RedisSshHostKeyPins.MAX_PINS; i++) {
            fields.put("host-" + i, "x");
        }

        assertThatThrownBy(() -> pins.pinIfAbsent("one-too-many.example.com", KEY))
                .hasMessageContaining("known_hosts");
        // A host that is already pinned is still answered.
        assertThat(pins.pinIfAbsent(HOST, KEY)).isEqualTo(KEY);
    }
}
