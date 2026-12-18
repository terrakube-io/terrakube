package io.terrakube.api.plugin.storage;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the API's metric names and exception type. The retry itself is tested in the common module
 * ({@code StorageRetrySupportTest}).
 */
class StorageRetryMetricsTest {

    @Test
    void recordsASuccessUnderTheApiTimer() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);

        assertEquals("ok", storageRetryMetrics.withRetry("aws", "read", () -> "ok"));

        assertNull(registry.find("terrakube.api.storage.failures").counter(), "no failure counter should be created on success");
        Timer successTimer = registry.find("terrakube.api.storage.duration")
                .tag("backend", "aws").tag("operation", "read").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void exhaustedRetriesThrowStorageUnavailableAndCountTheApiFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();
        RuntimeException last = new RuntimeException("third");

        StorageUnavailableException thrown = assertThrows(StorageUnavailableException.class, () -> storageRetryMetrics.withRetry("gcp", "write", () -> {
            if (calls.incrementAndGet() == 3) {
                throw last;
            }
            throw new RuntimeException("earlier");
        }));

        assertEquals("gcp write failed after 3 attempts", thrown.getMessage());
        assertSame(last, thrown.getCause());
        assertEquals(1.0, registry.counter("terrakube.api.storage.failures", "backend", "gcp", "operation", "write").count());
        Timer failureTimer = registry.find("terrakube.api.storage.duration")
                .tag("backend", "gcp").tag("operation", "write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void interruptedBackoffThrowsStorageUnavailable() {
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(new SimpleMeterRegistry());

        Thread.currentThread().interrupt();
        try {
            StorageUnavailableException thrown = assertThrows(StorageUnavailableException.class, () -> storageRetryMetrics.withRetry("aws", "state-write", () -> {
                throw new RuntimeException("boom");
            }));
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be preserved");
            assertEquals("aws state-write interrupted during retry backoff", thrown.getMessage());
            assertInstanceOf(InterruptedException.class, thrown.getCause());
        } finally {
            Thread.interrupted();
        }
    }
}
