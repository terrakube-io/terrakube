package io.terrakube.common.storage;

import io.micrometer.core.instrument.MeterRegistry;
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

/**
 * The retry, metrics and exceptions every application gets from {@link StorageRetrySupport}. The applications'
 * own tests prove their metric prefix and exception type.
 */
class StorageRetrySupportTest {

    private static final String FAILURES = "terrakube.test.storage.failures";
    private static final String DURATION = "terrakube.test.storage.duration";

    @Test
    void recordsASuccessTimerWithoutIncrementingFailuresOrRetrying() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TestStorageRetry storageRetry = new TestStorageRetry(registry);
        AtomicInteger calls = new AtomicInteger();

        String result = storageRetry.withRetry("aws", "read", () -> {
            calls.incrementAndGet();
            return "ok";
        });

        assertEquals("ok", result);
        assertEquals(1, calls.get(), "a successful call must not retry");
        assertNull(registry.find(FAILURES).counter(), "no failure counter should be created on success");
        Timer successTimer = registry.find(DURATION)
                .tag("backend", "aws").tag("operation", "read").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void retriesThreeTimesThenIncrementsTheFailureCounterAndThrows() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TestStorageRetry storageRetry = new TestStorageRetry(registry);
        AtomicInteger calls = new AtomicInteger();

        assertThrows(TestUnavailableException.class, () -> storageRetry.withRetry("gcp", "write", () -> {
            calls.incrementAndGet();
            throw new RuntimeException("boom");
        }));

        assertEquals(3, calls.get());
        assertEquals(1.0, registry.counter(FAILURES, "backend", "gcp", "operation", "write").count());
        Timer failureTimer = registry.find(DURATION)
                .tag("backend", "gcp").tag("operation", "write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void recoversOnRetryAfterATransientFailureWithoutCountingAFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TestStorageRetry storageRetry = new TestStorageRetry(registry);
        AtomicInteger calls = new AtomicInteger();

        String result = storageRetry.withRetry("aws", "state-write", () -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException("transient");
            }
            return "recovered";
        });

        assertEquals("recovered", result);
        assertEquals(2, calls.get());
        assertNull(registry.find(FAILURES).counter(), "a recovered call must not count as a failure");
        Timer successTimer = registry.find(DURATION)
                .tag("backend", "aws").tag("operation", "state-write").tag("outcome", "success").timer();
        assertEquals(1, successTimer.count());
    }

    @Test
    void abortsRetryLoopWhenInterruptedDuringBackoff() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TestStorageRetry storageRetry = new TestStorageRetry(registry);
        AtomicInteger calls = new AtomicInteger();

        RuntimeException failure = new RuntimeException("boom");

        Thread.currentThread().interrupt();
        try {
            TestUnavailableException thrown = assertThrows(TestUnavailableException.class, () -> storageRetry.withRetry("aws", "state-write", () -> {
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
        assertNull(registry.find(FAILURES).counter(), "an interrupt is not an exhausted retry");
        Timer failureTimer = registry.find(DURATION)
                .tag("backend", "aws").tag("operation", "state-write").tag("outcome", "failure").timer();
        assertEquals(1, failureTimer.count());
    }

    @Test
    void exhaustedRetriesKeepTheLastFailureAsTheCause() {
        TestStorageRetry storageRetry = new TestStorageRetry(new SimpleMeterRegistry());
        AtomicInteger calls = new AtomicInteger();
        RuntimeException last = new RuntimeException("third");

        TestUnavailableException thrown = assertThrows(TestUnavailableException.class, () -> storageRetry.withRetry("aws", "read", () -> {
            if (calls.incrementAndGet() == 3) {
                throw last;
            }
            throw new RuntimeException("earlier");
        }));

        assertEquals("aws read failed after 3 attempts", thrown.getMessage());
        assertSame(last, thrown.getCause());
    }

    @Test
    void errorsAreNotRetriedAndPropagateUnchanged() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TestStorageRetry storageRetry = new TestStorageRetry(registry);
        AtomicInteger calls = new AtomicInteger();
        AssertionError error = new AssertionError("fatal");

        AssertionError thrown = assertThrows(AssertionError.class, () -> storageRetry.withRetry("local", "read", () -> {
            calls.incrementAndGet();
            throw error;
        }));

        assertSame(error, thrown);
        assertEquals(1, calls.get());
        assertNull(registry.find(FAILURES).counter(), "an Error is not an exhausted retry");
        Timer timer = registry.find(DURATION)
                .tag("backend", "local").tag("operation", "read").tag("outcome", "success").timer();
        assertEquals(1, timer.count());
    }

    @Test
    void backsOff200ThenAnother500MillisecondsAndThenStops() {
        BackOffExecution backOff = StorageRetrySupport.RETRY_POLICY.getBackOff().start();

        assertEquals(200, backOff.nextBackOff());
        assertEquals(500, backOff.nextBackOff());
        assertEquals(BackOffExecution.STOP, backOff.nextBackOff());
    }

    @Test
    void waitsAtLeastTheConfiguredBackoffBetweenAttempts() {
        TestStorageRetry storageRetry = new TestStorageRetry(new SimpleMeterRegistry());
        List<Long> attemptNanos = new ArrayList<>();

        assertThrows(TestUnavailableException.class, () -> storageRetry.withRetry("aws", "read", () -> {
            attemptNanos.add(System.nanoTime());
            throw new RuntimeException("boom");
        }));

        assertEquals(3, attemptNanos.size());
        assertTrue(attemptNanos.get(1) - attemptNanos.get(0) >= 200_000_000L, "first backoff shorter than 200ms");
        assertTrue(attemptNanos.get(2) - attemptNanos.get(1) >= 500_000_000L, "second backoff shorter than 500ms");
    }

    /** What an application declares, with a metric prefix and exception of its own. */
    static class TestStorageRetry extends StorageRetrySupport {

        TestStorageRetry(MeterRegistry meterRegistry) {
            super(meterRegistry, "terrakube.test.storage", TestUnavailableException::new);
        }
    }

    static class TestUnavailableException extends RuntimeException {

        TestUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
