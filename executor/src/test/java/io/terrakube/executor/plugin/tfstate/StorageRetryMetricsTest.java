package io.terrakube.executor.plugin.tfstate;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageRetryMetricsTest {

    @Test
    void recordsASuccessTimerWithoutIncrementingFailuresOrRetrying() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();

        String result = storageRetryMetrics.withRetry("aws", "plan-read", () -> {
            calls.incrementAndGet();
            return "ok";
        });

        assertEquals("ok", result);
        assertEquals(1, calls.get(), "a successful call must not retry");
        assertNull(registry.find("terrakube.executor.storage.failures").counter(), "no failure counter should be created on success");
        Timer successTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "aws").tag("operation", "plan-read").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void retriesThreeTimesThenIncrementsTheFailureCounterAndThrows() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();

        assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("gcp", "state-write", () -> {
            calls.incrementAndGet();
            throw new RuntimeException("boom");
        }));

        assertEquals(3, calls.get());
        assertEquals(1.0, registry.counter("terrakube.executor.storage.failures", "backend", "gcp", "operation", "state-write").count());
        Timer failureTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "gcp").tag("operation", "state-write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void recoversOnRetryAfterATransientFailureWithoutCountingAFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();

        String result = storageRetryMetrics.withRetry("aws", "state-write", () -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException("transient");
            }
            return "recovered";
        });

        assertEquals("recovered", result);
        assertEquals(2, calls.get());
        assertNull(registry.find("terrakube.executor.storage.failures").counter(), "a recovered call must not count as a failure");
        Timer successTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "aws").tag("operation", "state-write").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void abortsRetryLoopWhenInterruptedDuringBackoff() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(registry);
        AtomicInteger calls = new AtomicInteger();

        RuntimeException failure = new RuntimeException("boom");

        Thread.currentThread().interrupt();
        try {
            TerraformStateUnavailableException thrown = assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("aws", "state-write", () -> {
                calls.incrementAndGet();
                throw failure;
            }));
            assertEquals(1, calls.get(), "an interrupted backoff must not spin through the remaining attempts");
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be preserved");
            assertEquals("aws state-write interrupted during retry backoff", thrown.getMessage());
            InterruptedException cause = assertInstanceOf(InterruptedException.class, thrown.getCause(),
                    "callers classify on getCause(), so the last failure must not be the cause");
            assertSame(failure, cause.getSuppressed()[0]);
        } finally {
            Thread.interrupted();
        }
        assertNull(registry.find("terrakube.executor.storage.failures").counter(), "an interrupt is not an exhausted retry");
        Timer failureTimer = registry.find("terrakube.executor.storage.duration")
                .tag("backend", "aws").tag("operation", "state-write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void exhaustedRetriesKeepTheLastFailureAsTheCause() {
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(new SimpleMeterRegistry());
        AtomicInteger calls = new AtomicInteger();
        RuntimeException last = new RuntimeException("third");

        TerraformStateUnavailableException thrown = assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("aws", "read", () -> {
            if (calls.incrementAndGet() == 3) {
                throw last;
            }
            throw new RuntimeException("earlier");
        }));

        assertEquals("aws read failed after 3 attempts", thrown.getMessage());
        assertSame(last, thrown.getCause());
    }

    @Test
    void backsOff200ThenAnother500MillisecondsAndThenStops() {
        BackOffExecution backOff = StorageRetryMetrics.RETRY_POLICY.getBackOff().start();

        assertEquals(200, backOff.nextBackOff());
        assertEquals(500, backOff.nextBackOff());
        assertEquals(BackOffExecution.STOP, backOff.nextBackOff());
    }

    @Test
    void waitsAtLeastTheConfiguredBackoffBetweenAttempts() {
        StorageRetryMetrics storageRetryMetrics = new StorageRetryMetrics(new SimpleMeterRegistry());
        List<Long> attemptNanos = new ArrayList<>();

        assertThrows(TerraformStateUnavailableException.class, () -> storageRetryMetrics.withRetry("aws", "read", () -> {
            attemptNanos.add(System.nanoTime());
            throw new RuntimeException("boom");
        }));

        assertEquals(3, attemptNanos.size());
        assertTrue(attemptNanos.get(1) - attemptNanos.get(0) >= 200_000_000L, "first backoff shorter than 200ms");
        assertTrue(attemptNanos.get(2) - attemptNanos.get(1) >= 500_000_000L, "second backoff shorter than 500ms");
    }
}
