package io.terrakube.api.plugin.registry;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * A short, shared history of registry cache hints. Each registry replica keeps its own cursor.
 * This is neither an authorization source nor a delivery guarantee. Cache expiry remains the
 * fallback if Redis or the bounded background writer is unavailable.
 */
@Service
@Slf4j
public class RegistryChangeFeed {
    static final String KEY = "terrakube:registry:changes:v1";
    static final int LIMIT = 256;
    static final int TTL_SECONDS = 15 * 60;

    // Same path segments the registry accepts. Slash cannot occur inside a segment.
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            redis.call('LPUSH', KEYS[1], ARGV[1])
            redis.call('LTRIM', KEYS[1], 0, ARGV[2])
            return redis.call('EXPIRE', KEYS[1], ARGV[3])
            """, Long.class);
    // One atomic read. An idle replica and a new replica need only the latest cursor.
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            local head = redis.call('LINDEX', KEYS[1], 0)
            if not head then return {} end
            if ARGV[1] == '' or string.sub(head, 1, 36) == ARGV[1] then return {head} end
            return redis.call('LRANGE', KEYS[1], 0, ARGV[2])
            """, List.class);

    private final StringRedisTemplate redis;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(LIMIT), Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
                    .name("registry-change-writer").factory());

    public RegistryChangeFeed(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public record Change(String kind, String organization, String name,
                         @JsonInclude(JsonInclude.Include.ALWAYS) String provider) {}

    public record Page(@JsonInclude(JsonInclude.Include.ALWAYS) UUID cursor, boolean reset, List<Change> changes) {}

    public void module(String organization, String name, String provider) {
        if (valid(organization) && valid(name) && valid(provider)) {
            changed(organization + "/" + name + "/" + provider);
        }
    }

    public void provider(String organization, String name) {
        if (valid(organization) && valid(name)) {
            changed(organization + "/" + name);
        }
    }

    private static boolean valid(String value) {
        return value != null && SEGMENT.matcher(value).matches();
    }

    private void changed(String address) {
        // The poller and publication transactions call before commit. Elide POSTCOMMIT hooks and
        // completed upload commands call after it. Never enqueue a hint for rolled-back data.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        enqueue(address);
                    }
                });
            }
            return;
        }
        enqueue(address);
    }

    private void enqueue(String address) {
        // Spring still has the committing thread's database resources bound during afterCommit.
        // Only the writer touches Redis. A full queue cannot fail a completed publication.
        try {
            writer.execute(() -> {
                try {
                    redis.execute(APPEND, List.of(KEY), UUID.randomUUID() + "/" + address,
                            Integer.toString(LIMIT - 1), Integer.toString(TTL_SECONDS));
                } catch (RuntimeException unavailable) {
                    log.debug("Could not append registry change ({})", unavailable.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException unavailable) {
            log.debug("Could not enqueue registry change ({})", unavailable.getClass().getSimpleName());
        }
    }

    /**
     * Null cursor means no retained events. Keep polling without 'after' until one appears. That
     * first cursor forces a reset, covering a change between an empty poll and the next request.
     * A reader that missed the tail must also discard its cache before adopting the new cursor.
     */
    public Page read(UUID after) {
        List<?> rows = redis.execute(READ, List.of(KEY), after == null ? "" : after.toString(), Integer.toString(LIMIT - 1));
        if (rows == null || rows.size() > LIMIT) {
            throw new IllegalStateException("Registry change history unavailable");
        }
        if (rows.isEmpty()) {
            return new Page(null, after != null, List.of());
        }
        UUID cursor = null;
        List<Change> changes = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof String text) || text.length() > 36 + 3 * 129) {
                throw new IllegalStateException("Invalid registry change");
            }
            String[] fields = text.split("/", -1);
            if ((fields.length != 3 && fields.length != 4) || fields[0].length() != 36
                    || !valid(fields[1]) || !valid(fields[2]) || (fields.length == 4 && !valid(fields[3]))) {
                throw new IllegalStateException("Invalid registry change");
            }
            UUID id = UUID.fromString(fields[0]);
            if (cursor == null) {
                cursor = id;
            }
            if (id.equals(after)) {
                return new Page(cursor, false, List.copyOf(changes.reversed()));
            }
            changes.add(fields.length == 4
                    ? new Change("module", fields[1], fields[2], fields[3])
                    : new Change("provider", fields[1], fields[2], null));
        }
        return new Page(cursor, true, List.of());
    }

    @PreDestroy
    void close() {
        writer.shutdownNow();
    }
}
