package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Stages encrypted {@link ExecutorContext} payloads in Redis keyed by SHA-256 of a single-use,
 * 256-bit opaque bootstrap token ({@code tkb_...}) and consumes them atomically via {@code GETDEL}.
 */
@Slf4j
@Service
public class ExecutorBootstrapTokenService {

    public static final String BOOTSTRAP_TOKEN_PREFIX = "tkb_";
    static final String REDIS_KEY_PREFIX = "executor-bootstrap:";
    private static final int TOKEN_RANDOM_BYTES = 32;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^tkb_[A-Za-z0-9_-]{36,124}$");

    private final RedisTemplate<String, Object> redisTemplate;
    private final EncryptionService encryptionService;
    private final ObjectMapper objectMapper;
    private final Duration ttl;
    private final SecureRandom secureRandom = new SecureRandom();

    public ExecutorBootstrapTokenService(
            RedisTemplate<String, Object> redisTemplate,
            EncryptionService encryptionService,
            ObjectMapper objectMapper,
            @Value("${io.terrakube.executor.bootstrap-auth.ttl-minutes:10}") long ttlMinutes) {
        if (ttlMinutes <= 0) {
            throw new IllegalArgumentException("io.terrakube.executor.bootstrap-auth.ttl-minutes must be positive");
        }
        this.redisTemplate = redisTemplate;
        this.encryptionService = encryptionService;
        this.objectMapper = objectMapper;
        this.ttl = Duration.ofMinutes(ttlMinutes);
    }

    private static final String PENDING = "executor-bootstrap-pending";

    public void track(String attempt) {
        redisTemplate.opsForZSet().add(PENDING, attempt, System.currentTimeMillis() + ttl.toMillis() + 60000L);
    }

    public java.util.Set<Object> overdue() {
        return redisTemplate.opsForZSet().rangeByScore(PENDING, 0, System.currentTimeMillis(), 0, 100);
    }

    public boolean finish(String attempt) {
        return Long.valueOf(1).equals(redisTemplate.opsForZSet().remove(PENDING, attempt));
    }

    public void revoke(String rawToken) {
        redisTemplate.delete(redisKeyFor(rawToken));
    }

    public String stage(ExecutorContext context) throws ExecutionException {
        if (context == null) {
            throw new IllegalArgumentException("ExecutorContext is required");
        }
        byte[] randomBytes = new byte[TOKEN_RANDOM_BYTES];
        secureRandom.nextBytes(randomBytes);
        String rawToken = BOOTSTRAP_TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String redisKey = redisKeyFor(rawToken);

        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(context);
        } catch (JsonProcessingException e) {
            throw new ExecutionException("Failed to serialize ExecutorContext for bootstrap staging", e);
        }
        String encrypted = encryptionService.encrypt(serialized);
        redisTemplate.opsForValue().set(redisKey, encrypted, ttl);
        return rawToken;
    }

    public Optional<String> consumeJson(String rawToken) {
        if (!isValidFormat(rawToken)) {
            return Optional.empty();
        }
        String redisKey = redisKeyFor(rawToken);
        Object stored = redisTemplate.opsForValue().getAndDelete(redisKey);
        if (!(stored instanceof String encrypted) || encrypted.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(encryptionService.decrypt(encrypted));
    }

    public static boolean isValidFormat(String rawToken) {
        return rawToken != null && TOKEN_PATTERN.matcher(rawToken).matches();
    }

    static String redisKeyFor(String rawToken) {
        return REDIS_KEY_PREFIX + sha256Hex(rawToken);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
