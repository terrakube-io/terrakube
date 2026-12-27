package io.terrakube.executor.service.terraform.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.executor.configuration.StructuredOutputProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructuredOutputPersistenceQueueTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private StructuredSnapshot snap(String step, long seq, String addr) {
        Map<String, Object> row = new HashMap<>();
        row.put("address", addr);
        return StructuredSnapshot.copyOf("o", "1", step, StructuredSnapshot.Phase.PLAN, seq, false,
                List.of(row), List.of(), mapper);
    }

    private StructuredSnapshot finalSnap(String step, long seq, String addr) {
        Map<String, Object> row = new HashMap<>();
        row.put("address", addr);
        return StructuredSnapshot.copyOf("o", "1", step, StructuredSnapshot.Phase.PLAN, seq, true,
                List.of(row), List.of(), mapper);
    }

    private StructuredOutputProperties props(int capacity) {
        StructuredOutputProperties p = new StructuredOutputProperties();
        p.setQueueCapacity(capacity);
        p.setMaxPersistAttempts(2);
        p.setInitialBackoffMs(1);
        p.setMaxBackoffMs(2);
        p.setRecoveryInitialDelayMs(100);
        p.setRecoveryMaxDelayMs(200);
        p.setRecoveryRetentionMs(60_000);
        p.setRecoveryMaxRetained(4);
        return p;
    }

    private io.terrakube.executor.configuration.ExecutorFlagsProperties flags(boolean recovery) {
        io.terrakube.executor.configuration.ExecutorFlagsProperties f =
                new io.terrakube.executor.configuration.ExecutorFlagsProperties();
        f.setStructuredOutputRecovery(recovery);
        return f;
    }

    private StructuredOutputPersistenceQueue started(StructuredSnapshotPersister persister, SimpleMeterRegistry reg, int capacity) {
        return started(persister, reg, capacity, false);
    }

    private StructuredOutputPersistenceQueue started(StructuredSnapshotPersister persister, SimpleMeterRegistry reg,
                                                     int capacity, boolean recovery) {
        StructuredOutputPersistenceQueue queue =
                new StructuredOutputPersistenceQueue(props(capacity), flags(recovery), reg, persister);
        queue.start();
        return queue;
    }

    @Test
    void submitReturnsImmediatelyEvenWhenPersisterBlocks() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        StructuredSnapshotPersister slow = s -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(slow, new SimpleMeterRegistry(), 256);

        long startNanos = System.nanoTime();
        for (int i = 0; i < 200; i++) {
            queue.submit(snap("step-1", i, "a" + i));
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(elapsedMs < 500, "200 submits blocked for " + elapsedMs + "ms");
        release.countDown();
        queue.stop();
    }

    @Test
    void coalescesRepeatedUpdatesForTheSameKey() throws Exception {
        List<StructuredSnapshot> persisted = Collections.synchronizedList(new java.util.ArrayList<>());
        CountDownLatch gate = new CountDownLatch(1);
        StructuredSnapshotPersister capture = s -> {
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            persisted.add(s);
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(capture, new SimpleMeterRegistry(), 256);

        for (int i = 0; i < 20; i++) {
            queue.submit(snap("step-1", i, "addr" + i));
        }
        gate.countDown();

        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertTrue(persisted.size() < 20, "expected coalescing, persisted " + persisted.size());
        assertEquals("addr19", persisted.get(persisted.size() - 1).getChanges().get(0).get("address"));
        queue.stop();
    }

    @Test
    void dropsOldestWhenFullAndCountsIt() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountDownLatch block = new CountDownLatch(1);
        StructuredSnapshotPersister stuck = s -> {
            try {
                block.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(stuck, registry, 4);

        for (int i = 0; i < 20; i++) {
            queue.submit(snap("step-" + i, i, "a"));
        }

        assertTrue(queue.queueDepth() <= 5, "depth was " + queue.queueDepth());
        assertTrue(registry.get("terrakube.executor.structured.output.dropped").counter().count() >= 10);
        block.countDown();
        queue.stop();
    }

    @Test
    void persistFailureIsCountedAndNeverThrows() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StructuredOutputPersistenceQueue queue = started(s -> false, registry, 64);

        queue.submit(snap("step-1", 1, "a"));

        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.persist.failures")
                .tag("phase", "plan").counter().count());
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.persist")
                .tag("outcome", "failure").counter().count());
        queue.stop();
    }

    @Test
    void persisterThrowingIsSwallowedAndRetried() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        int[] calls = {0};
        StructuredSnapshotPersister flaky = s -> {
            calls[0]++;
            if (calls[0] == 1) {
                throw new RuntimeException("boom");
            }
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(flaky, registry, 64);

        queue.submit(snap("step-1", 1, "a"));

        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(2, calls[0]);
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.persist")
                .tag("outcome", "success").counter().count());
        queue.stop();
    }

    @Test
    void awaitDrainDoesNotReportDrainedWhileADequeuedSnapshotIsUnpersisted() throws Exception {
        List<StructuredSnapshot> persisted = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredOutputPersistenceQueue queue = new StructuredOutputPersistenceQueue(
                props(64), flags(false), new SimpleMeterRegistry(), s -> persisted.add(s));
        // Probe from inside the window between the worker taking the snapshot and persisting it.
        java.util.concurrent.atomic.AtomicBoolean drainedInWindow = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch probed = new CountDownLatch(1);
        queue.afterDequeue = () -> {
            drainedInWindow.set(queue.awaitDrain(Duration.ZERO));
            probed.countDown();
        };
        queue.start();

        queue.submit(finalSnap("step-1", 1, "a"));

        assertTrue(probed.await(5, TimeUnit.SECONDS));
        assertFalse(drainedInWindow.get(), "awaitDrain reported drained while a snapshot was in flight");
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(1, persisted.size());
        queue.stop();
    }

    // --- delayed recovery -------------------------------------------------------------------

    @Test
    void retainsNewestSnapshotAfterRetryExhaustion() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StructuredOutputPersistenceQueue queue = started(s -> false, registry, 64, true);

        queue.submit(finalSnap("step-1", 1, "a"));

        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(1, queue.retainedDepth());
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.recovery.pending").gauge().value());
        queue.stop();
    }

    @Test
    void recoverRetainedPersistsOnceStorageRecovers() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        java.util.concurrent.atomic.AtomicBoolean healthy = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<Long> persistedSequences = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredSnapshotPersister persister = s -> {
            if (!healthy.get()) {
                return false;
            }
            persistedSequences.add(s.getSequence());
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(persister, registry, 64, true);

        queue.submit(snap("step-1", 1, "a"));
        queue.submit(finalSnap("step-1", 2, "b")); // newer supersedes the retained progress snapshot
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(1, queue.retainedDepth());

        healthy.set(true);
        Thread.sleep(200); // let the retained entry become due (recovery-initial-delay = 100ms)
        queue.recoverRetained();

        assertEquals(0, queue.retainedDepth());
        assertEquals(List.of(2L), persistedSequences);
        assertTrue(registry.get("terrakube.executor.structured.output.recovery.attempts").counter().count() >= 1);
        queue.stop();
    }

    @Test
    void recoveryRetentionExpiryRemovesTheSnapshotAndCountsIt() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StructuredOutputProperties p = props(64);
        p.setRecoveryRetentionMs(1);
        StructuredOutputPersistenceQueue queue =
                new StructuredOutputPersistenceQueue(p, flags(true), registry, s -> false);
        queue.start();

        queue.submit(finalSnap("step-1", 1, "a"));
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        Thread.sleep(150);
        queue.recoverRetained();

        assertEquals(0, queue.retainedDepth());
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.recovery.expired").counter().count());
        queue.stop();
    }

    @Test
    void retainedCapacityKeepsFinalSnapshotsOverProgress() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // recoveryMaxRetained = 4 (see props)
        java.util.concurrent.atomic.AtomicBoolean healthy = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<String> persistedSteps = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredSnapshotPersister persister = s -> {
            if (!healthy.get()) {
                return false;
            }
            persistedSteps.add(s.getStepId());
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(persister, registry, 64, true);

        queue.submit(finalSnap("final-step", 1, "a"));
        for (int i = 0; i < 8; i++) {
            queue.submit(snap("progress-" + i, 10 + i, "a"));
        }
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));

        assertEquals(4, queue.retainedDepth());
        assertTrue(registry.get("terrakube.executor.structured.output.recovery.evictions").counter().count() >= 4);

        healthy.set(true);
        Thread.sleep(200);
        queue.recoverRetained();
        assertTrue(persistedSteps.contains("final-step"), "final snapshot must survive eviction: " + persistedSteps);
        queue.stop();
    }

    @Test
    void pendingCapacityEvictsProgressBeforeFinal() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountDownLatch block = new CountDownLatch(1);
        List<String> persistedSteps = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredSnapshotPersister persister = s -> {
            try {
                block.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            persistedSteps.add(s.getStepId());
            return true;
        };
        StructuredOutputPersistenceQueue queue = started(persister, registry, 2, false);

        queue.submit(finalSnap("final-step", 1, "a")); // worker picks this up and blocks on it
        Thread.sleep(50);
        queue.submit(snap("progress-a", 2, "a"));
        queue.submit(snap("progress-b", 3, "a"));
        queue.submit(snap("progress-c", 4, "a")); // forces an eviction among the pending progress rows

        block.countDown();
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertTrue(persistedSteps.contains("final-step"), "final snapshot must not be evicted: " + persistedSteps);
        queue.stop();
    }

    private StructuredSnapshot bigSnap(String step, long seq, boolean isFinal, int chars) {
        Map<String, Object> row = new HashMap<>();
        row.put("address", "x".repeat(chars));
        return StructuredSnapshot.copyOf("o", "1", step, StructuredSnapshot.Phase.PLAN, seq, isFinal,
                List.of(row), List.of(), mapper);
    }

    private StructuredOutputPersistenceQueue startedWithByteBudgets(StructuredSnapshotPersister persister,
                                                                    SimpleMeterRegistry reg, long queueMaxBytes,
                                                                    long retainedMaxBytes, boolean recovery) {
        StructuredOutputProperties p = props(256);
        p.setQueueMaxBytes(queueMaxBytes);
        p.setRecoveryMaxRetainedBytes(retainedMaxBytes);
        StructuredOutputPersistenceQueue queue = new StructuredOutputPersistenceQueue(p, flags(recovery), reg, persister);
        queue.start();
        return queue;
    }

    @Test
    void theSnapshotsWaitingToBePersistedStayWithinTheirByteBudgetAndProgressGoBeforeFinal() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountDownLatch block = new CountDownLatch(1);
        List<String> persistedSteps = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredSnapshotPersister persister = s -> {
            try {
                block.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            persistedSteps.add(s.getStepId());
            return true;
        };
        long oneSnapshot = bigSnap("probe", 1, false, 10_000).getEstimatedBytes();
        StructuredOutputPersistenceQueue queue = startedWithByteBudgets(persister, registry, oneSnapshot * 3, 0, false);

        queue.submit(bigSnap("blocked-first", 1, false, 10_000)); // the worker takes it and blocks
        Thread.sleep(50);
        queue.submit(bigSnap("final-step", 2, true, 10_000));
        for (int i = 0; i < 20; i++) {
            queue.submit(bigSnap("progress-" + i, 10 + i, false, 10_000));
            assertTrue(queue.pendingBytes() <= oneSnapshot * 3, "queue holds " + queue.pendingBytes());
        }

        block.countDown();
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertTrue(persistedSteps.contains("final-step"), "final snapshot must not be evicted: " + persistedSteps);
        assertTrue(registry.get("terrakube.executor.structured.output.dropped").tag("reason", "bytes").counter().count() >= 15);
        queue.stop();
    }

    @Test
    void aSingleSnapshotLargerThanTheBudgetIsStillAccepted() throws Exception {
        List<String> persistedSteps = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredOutputPersistenceQueue queue = startedWithByteBudgets(s -> {
            persistedSteps.add(s.getStepId());
            return true;
        }, new SimpleMeterRegistry(), 1_000, 0, false);

        queue.submit(bigSnap("huge-final", 1, true, 200_000));

        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(List.of("huge-final"), persistedSteps);
        queue.stop();
    }

    @Test
    void aNewSnapshotForTheSameStepReplacesTheOldOneInsteadOfCountingTwice() throws Exception {
        CountDownLatch block = new CountDownLatch(1);
        StructuredSnapshotPersister persister = s -> {
            try {
                block.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        };
        long oneSnapshot = bigSnap("probe", 1, false, 10_000).getEstimatedBytes();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StructuredOutputPersistenceQueue queue = startedWithByteBudgets(persister, registry, oneSnapshot + 100, 0, false);
        queue.submit(bigSnap("blocked-first", 1, false, 10_000));
        Thread.sleep(50);

        for (int i = 0; i < 10; i++) {
            queue.submit(bigSnap("same-step", 10 + i, false, 10_000));
        }

        assertEquals(1, queue.queueDepth());
        assertEquals(0, registry.find("terrakube.executor.structured.output.dropped").counters().stream()
                .mapToDouble(counter -> counter.count()).sum());
        block.countDown();
        queue.stop();
    }

    @Test
    void theSnapshotsRetainedForRecoveryStayWithinTheirByteBudgetAndKeepTheFinalOne() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        java.util.concurrent.atomic.AtomicBoolean healthy = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<String> persistedSteps = Collections.synchronizedList(new java.util.ArrayList<>());
        StructuredSnapshotPersister persister = s -> {
            if (!healthy.get()) {
                return false;
            }
            persistedSteps.add(s.getStepId());
            return true;
        };
        long oneSnapshot = bigSnap("probe", 1, false, 10_000).getEstimatedBytes();
        StructuredOutputPersistenceQueue queue =
                startedWithByteBudgets(persister, registry, 0, oneSnapshot * 2 + 100, true);

        queue.submit(bigSnap("final-step", 1, true, 10_000));
        for (int i = 0; i < 6; i++) {
            queue.submit(bigSnap("progress-" + i, 10 + i, false, 10_000));
        }
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));

        assertTrue(queue.retainedDepth() <= 2, "retained " + queue.retainedDepth());
        assertTrue(registry.get("terrakube.executor.structured.output.recovery.evictions").counter().count() >= 4);

        healthy.set(true);
        Thread.sleep(200);
        queue.recoverRetained();
        assertTrue(persistedSteps.contains("final-step"), "final snapshot must survive eviction: " + persistedSteps);
        queue.stop();
    }

    @Test
    void aLargerSnapshotForAKeyThatIsAlreadyRetainedStillFitsTheRecoveryBudget() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StructuredSnapshotPersister alwaysFailing = s -> false;
        long oneSnapshot = bigSnap("probe", 1, false, 10_000).getEstimatedBytes();
        StructuredOutputPersistenceQueue queue =
                startedWithByteBudgets(alwaysFailing, registry, 0, oneSnapshot * 2 + 100, true);

        queue.submit(bigSnap("step-a", 1, false, 10_000));
        queue.submit(bigSnap("step-b", 2, false, 10_000));
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(2, queue.retainedDepth());

        // The next snapshot of step-a is half as big again: it does not fit next to step-b.
        queue.submit(bigSnap("step-a", 3, false, 15_000));
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));

        assertEquals(1, queue.retainedDepth(), "the other retained snapshot has to make room");
        assertTrue(registry.get("terrakube.executor.structured.output.recovery.evictions").counter().count() >= 1);
        queue.stop();
    }

    @Test
    void snapshotsSubmittedFromManyThreadsStayWithinTheQueueByteBudget() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountDownLatch block = new CountDownLatch(1);
        StructuredSnapshotPersister blocked = s -> {
            try {
                block.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        };
        long oneSnapshot = bigSnap("probe", 1, false, 10_000).getEstimatedBytes();
        long budget = oneSnapshot * 5 + 100;
        StructuredOutputPersistenceQueue queue = startedWithByteBudgets(blocked, registry, budget, 0, false);

        int threads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            done.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 25; i++) {
                    queue.submit(bigSnap("t" + thread + "-" + i, 10L + i, false, 10_000));
                }
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> future : done) {
            future.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }

        assertTrue(queue.pendingBytes() <= budget, "pending " + queue.pendingBytes() + " budget " + budget);
        block.countDown();
        pool.shutdownNow();
        queue.stop();
    }

    @Test
    void anInterruptDuringBackoffWhileRunningStillMakesTheRemainingAttempts() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean interruptedOnLastAttempt = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch lastAttempt = new CountDownLatch(1);
        StructuredSnapshotPersister persister = s -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                // The backoff sleep after this attempt is interrupted while the queue is still running.
                Thread.currentThread().interrupt();
                return false;
            }
            if (call == 2) {
                return false;
            }
            interruptedOnLastAttempt.set(Thread.currentThread().isInterrupted());
            lastAttempt.countDown();
            return true;
        };
        StructuredOutputProperties properties = props(256);
        properties.setMaxPersistAttempts(3);
        StructuredOutputPersistenceQueue queue =
                new StructuredOutputPersistenceQueue(properties, flags(false), registry, persister);
        queue.start();

        queue.submit(snap("step-1", 1, "a"));

        assertTrue(lastAttempt.await(5, TimeUnit.SECONDS), "the remaining attempts were not made");
        assertEquals(3, calls.get());
        assertTrue(interruptedOnLastAttempt.get(), "the interrupt flag must be restored, not swallowed");
        assertTrue(queue.awaitDrain(Duration.ofSeconds(5)));
        assertEquals(1.0, registry.get("terrakube.executor.structured.output.persist").tag("outcome", "success").counter().count());
        queue.stop();
    }

    @Test
    void stopBeforeTheWorkerStartsReturnsAtOnceAndTheWorkerNeverRuns() throws Exception {
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor =
                io.terrakube.executor.configuration.ExecutorThreadPoolConfiguration.createStructuredOutputPersistenceExecutor();
        CountDownLatch release = new CountDownLatch(1);
        try {
            // Keep the only thread busy so the worker loop stays in the queue.
            executor.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            java.util.concurrent.atomic.AtomicInteger persisted = new java.util.concurrent.atomic.AtomicInteger();
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            StructuredOutputPersistenceQueue queue = new StructuredOutputPersistenceQueue(props(4), flags(false),
                    registry, s -> persisted.incrementAndGet() > 0, executor, null);
            queue.start();
            queue.submit(snap("s1", 1, "a"));

            long startedAt = System.nanoTime();
            queue.stop();
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) < 2_000,
                    "stop() waited for a worker that never started");

            release.countDown();
            CountDownLatch idle = new CountDownLatch(1);
            executeOnceTheQueueHasRoom(executor, idle::countDown);
            assertTrue(idle.await(10, TimeUnit.SECONDS));
            assertEquals(0, persisted.get());
            assertEquals(1.0, registry.get("terrakube.executor.structured.output.dropped").tag("reason", "shutdown").counter().count());
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    // The worker that stop() cancelled keeps the only queue slot until the thread takes it, so a task
    // submitted right after the thread is released can still be refused.
    private static void executeOnceTheQueueHasRoom(
            org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor, Runnable task) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                executor.execute(task);
                return;
            } catch (org.springframework.core.task.TaskRejectedException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }
    }
}
