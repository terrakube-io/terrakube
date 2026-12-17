package io.terrakube.common.ssh;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Pins in one Redis hash, shared by the API and the executor. Plain strings on purpose: the two
 * services configure their own RedisTemplate serializers, and both must read what the other wrote.
 *
 * <p>Each value carries an HMAC over the host and the key, keyed from the internal secret the
 * services already share. Code that can write to Redis but does not hold that secret (job code that
 * learned the Redis password, say) cannot plant a pin for another organization's git host; a value
 * that fails the check refuses the connection. Without an internal secret nothing can be pinned.
 */
public class RedisSshHostKeyPins implements SshHostKeyPins {

    private static final Logger log = LoggerFactory.getLogger(RedisSshHostKeyPins.class);

    public static final String KEY = "terrakube:ssh-host-key-pins";
    /** A bound on the hash, so repositories that name many submodule hosts cannot grow Redis forever. */
    static final long MAX_PINS = 10_000;
    private static final String HMAC = "HmacSHA256";
    private static final byte[] KEY_PURPOSE = "terrakube ssh host key pins v1".getBytes(StandardCharsets.UTF_8);

    private final HashOperations<String, String, String> hash;
    private final byte[] macKey;

    public RedisSshHostKeyPins(RedisConnectionFactory connectionFactory, String internalSecret) {
        this(stringHash(connectionFactory), internalSecret);
    }

    RedisSshHostKeyPins(HashOperations<String, String, String> hash, String internalSecret) {
        this.hash = hash;
        this.macKey = deriveKey(internalSecret);
        if (macKey == null) {
            log.error("No internal secret: SSH host keys cannot be pinned, and clones of hosts that are not "
                    + "built in or in the known_hosts file will be refused");
        }
    }

    private static HashOperations<String, String, String> stringHash(RedisConnectionFactory connectionFactory) {
        StringRedisTemplate template = new StringRedisTemplate(connectionFactory);
        template.afterPropertiesSet();
        return template.opsForHash();
    }

    private static byte[] deriveKey(String internalSecret) {
        if (internalSecret == null || internalSecret.isBlank()) {
            return null;
        }
        return hmac(internalSecret.getBytes(StandardCharsets.UTF_8), KEY_PURPOSE);
    }

    private static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private String tag(String host, String key) {
        byte[] message = (host + "\n" + key).getBytes(StandardCharsets.UTF_8);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(macKey, message));
    }

    @Override
    public Optional<String> find(String host) {
        String stored = hash.get(KEY, host);
        if (stored == null) {
            return Optional.empty();
        }
        int separator = stored.lastIndexOf(' ');
        String key = separator > 0 ? stored.substring(0, separator) : "";
        String storedTag = separator > 0 ? stored.substring(separator + 1) : "";
        if (macKey == null || !MessageDigest.isEqual(
                tag(host, key).getBytes(StandardCharsets.UTF_8), storedTag.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalStateException("the pinned host key for " + host + " in Redis hash '" + KEY
                    + "' is not authentic; delete that field if you did not expect this");
        }
        return Optional.of(key);
    }

    @Override
    public boolean canPin() {
        return macKey != null;
    }

    @Override
    public String pinIfAbsent(String host, String key) {
        if (macKey == null) {
            throw new IllegalStateException("SSH host keys cannot be pinned without an internal secret");
        }
        if (!hash.hasKey(KEY, host) && hash.size(KEY) >= MAX_PINS) {
            throw new IllegalStateException("Redis hash '" + KEY + "' already holds " + MAX_PINS
                    + " pinned SSH host keys; add this host to the known_hosts file instead");
        }
        hash.putIfAbsent(KEY, host, key + " " + tag(host, key));
        return find(host).orElseThrow();
    }
}
