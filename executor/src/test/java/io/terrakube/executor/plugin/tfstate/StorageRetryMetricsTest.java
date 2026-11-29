package io.terrakube.executor.plugin.tfstate;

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
 * Proves the executor's metric names and exception type. The retry itself is tested in the common module
 * ({@code StorageRetrySupportTest}).
 */
class StorageRetryMetricsTest {

    @Test
    void recordsASuccessUnderTheExecutorTimer() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);

        assertEquals("ok", storageRetryMetrics.withRetry("aws", "plan-read", () -> "ok"));

        assertNull(registry.find("terrakube.executor.storage.failures").counter(), "no failure counter should be created on success");
        Timer successTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "aws").tag("operation", "plan-read").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void exhaustedRetriesThrowTerraformStateUnavailableAndCountTheExecutorFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();
        RuntimeException last = new RuntimeException("third");

        TerraformStateUnavailableException thrown = assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("gcp", "state-write", () -> {
            if (calls.incrementAndGet() == 3) {
                throw last;
            }
            throw new RuntimeException("earlier");
        }));

        assertEquals("gcp state-write failed after 3 attempts", thrown.getMessage());
        assertSame(last, thrown.getCause());
        assertEquals(1.0, registry.counter("terrakube.executor.storage.failures", "backend", "gcp", "operation", "state-write").count());
        Timer failureTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "gcp").tag("operation", "state-write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void interruptedBackoffThrowsTerraformStateUnavailable() {
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(new SimpleMeterRegistry());

        Thread.currentThread().interrupt();
        try {
            TerraformStateUnavailableException thrown = assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("aws", "state-write", () -> {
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
