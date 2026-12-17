package io.terrakube.executor.service.terraform.structured;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.executor.configuration.ExecutorFlagsProperties;
import io.terrakube.executor.configuration.ExecutorThreadPoolConfiguration;
import io.terrakube.executor.configuration.StructuredOutputProperties;
import io.terrakube.executor.service.terraform.ContextRevision;
import io.terrakube.executor.service.terraform.structured.StructuredSnapshot.Key;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded, coalescing, retrying hand-off between the Terraform/OpenTofu process-output reader
 * threads and job-context persistence.
 *
 * <ul>
 *   <li>{@link #submit} never blocks and never throws - it coalesces by {@code (jobId, stepId,
 *       phase)} so only the newest unsaved snapshot for a step survives, and evicts an older
 *       snapshot (preferring a non-final one for the same job/step) when full.</li>
 *   <li>A single worker thread does the GET/merge/POST + SSE via {@link StructuredSnapshotPersister},
 *       retrying with capped exponential backoff.</li>
 *   <li>On retry-budget exhaustion the newest snapshot per key is <em>retained</em> and retried by a
 *       separate scheduled thread on a slow jittered cadence until it persists or the recovery
 *       retention period expires - so a brief context-store outage does not permanently lose it.</li>
 *   <li>Saturation, HTTP/S3/Redis/serialization/SSE failures are counted and logged; none of them
 *       change or block a Terraform run.</li>
 * </ul>
 */
@Slf4j
@Service
public class StructuredOutputPersistenceQueue {

    private final Map<Key, StructuredSnapshot> pending = new ConcurrentHashMap<>();
    private final Map<Key, RetainedSnapshot> retained = new ConcurrentHashMap<>();
    private final Semaphore signal = new Semaphore(0);
    private final Object drainLock = new Object();

    private final int capacity;
    private final long queueMaxBytes;
    private final long recoveryMaxRetainedBytes;
    private final int maxAttempts;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final boolean recoveryEnabled;
    private final long recoveryRetentionMs;
    private final long recoveryInitialDelayMs;
    private final long recoveryMaxDelayMs;
    private final int recoveryMaxRetained;
    private final MeterRegistry meterRegistry;
    private final StructuredSnapshotPersister persister;
    private final ThreadPoolTaskExecutor persistenceExecutor;
    private final TaskScheduler recoveryScheduler;
    private final boolean ownsExecutors;

    private volatile boolean running;
    private volatile boolean persisting;
    private Worker worker;
    private ScheduledFuture<?> recoveryFuture;
    // Test seam: runs on the worker after a snapshot leaves `pending` and before it is persisted.
    volatile Runnable afterDequeue = () -> { };

    /**
     * One submission of {@link #runLoop}. Whoever sets {@code claimed} first owns it: the loop, when it starts,
     * or {@link #stop()}, when it comes first, so the loop never starts and nothing waits for it. {@code done}
     * belongs to this submission only, so a loop left over from an earlier start cannot count down a later one.
     */
    private record Worker(Future<?> future, AtomicBoolean claimed, CountDownLatch done) {
    }

    /** One snapshot held for delayed recovery after its normal retry budget was spent. */
    private static final class RetainedSnapshot {
        private final AtomicReference<StructuredSnapshot> snapshot;
        private final long firstRetainedAtEpochMs;
        private final AtomicLong nextAttemptAtEpochMs;
        private final AtomicLong currentDelayMs;

        RetainedSnapshot(StructuredSnapshot snapshot, long now, long initialDelayMs) {
            this.snapshot = new AtomicReference<>(snapshot);
            this.firstRetainedAtEpochMs = now;
            this.currentDelayMs = new AtomicLong(initialDelayMs);
            this.nextAttemptAtEpochMs = new AtomicLong(now + jitter(initialDelayMs));
        }
    }

    @Autowired
    public StructuredOutputPersistenceQueue(StructuredOutputProperties properties,
                                            ExecutorFlagsProperties flags,
                                            MeterRegistry meterRegistry,
                                            // @Lazy breaks the construction cycle: the persister
                                            // depends (transitively) on Plan/ApplyStructuredOutputService,
                                            // which depend on this queue.
                                            @Lazy StructuredSnapshotPersister persister,
                                            @Qualifier("structuredOutputPersistenceExecutor") ThreadPoolTaskExecutor persistenceExecutor,
                                            @Qualifier("structuredOutputRecoveryScheduler") TaskScheduler recoveryScheduler) {
        this(properties, flags, meterRegistry, persister, persistenceExecutor, recoveryScheduler, false);
    }

    public StructuredOutputPersistenceQueue(StructuredOutputProperties properties,
                                            ExecutorFlagsProperties flags,
                                            MeterRegistry meterRegistry,
                                            StructuredSnapshotPersister persister) {
        this(properties, flags, meterRegistry, persister,
                ExecutorThreadPoolConfiguration.createStructuredOutputPersistenceExecutor(),
                flags.isStructuredOutputRecovery()
                        ? ExecutorThreadPoolConfiguration.createStructuredOutputRecoveryScheduler()
                        : null,
                true);
    }

    private StructuredOutputPersistenceQueue(StructuredOutputProperties properties,
                                             ExecutorFlagsProperties flags,
                                             MeterRegistry meterRegistry,
                                             StructuredSnapshotPersister persister,
                                             ThreadPoolTaskExecutor persistenceExecutor,
                                             TaskScheduler recoveryScheduler,
                                             boolean ownsExecutors) {
        this.capacity = Math.max(1, properties.getQueueCapacity());
        this.queueMaxBytes = properties.getQueueMaxBytes();
        this.recoveryMaxRetainedBytes = properties.getRecoveryMaxRetainedBytes();
        this.maxAttempts = Math.max(1, properties.getMaxPersistAttempts());
        this.initialBackoffMs = Math.max(0, properties.getInitialBackoffMs());
        this.maxBackoffMs = Math.max(this.initialBackoffMs, properties.getMaxBackoffMs());
        this.recoveryEnabled = flags.isStructuredOutputRecovery();
        this.recoveryRetentionMs = Math.max(0, properties.getRecoveryRetentionMs());
        this.recoveryInitialDelayMs = Math.max(100, properties.getRecoveryInitialDelayMs());
        this.recoveryMaxDelayMs = Math.max(this.recoveryInitialDelayMs, properties.getRecoveryMaxDelayMs());
        this.recoveryMaxRetained = Math.max(1, properties.getRecoveryMaxRetained());
        this.meterRegistry = meterRegistry;
        this.persister = persister;
        this.persistenceExecutor = persistenceExecutor;
        this.recoveryScheduler = recoveryScheduler;
        this.ownsExecutors = ownsExecutors;
        Gauge.builder("terrakube.executor.structured.output.queue.depth", pending, Map::size)
                .description("Structured-output snapshots waiting to be persisted")
                .register(meterRegistry);
        Gauge.builder("terrakube.executor.structured.output.queue.bytes", this, StructuredOutputPersistenceQueue::pendingBytes)
                .description("Estimated bytes of the structured-output snapshots waiting to be persisted")
                .register(meterRegistry);
        Gauge.builder("terrakube.executor.structured.output.recovery.pending", retained, Map::size)
                .description("Structured-output snapshots retained for delayed recovery")
                .register(meterRegistry);
    }

    @PostConstruct
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        AtomicBoolean claimed = new AtomicBoolean();
        CountDownLatch done = new CountDownLatch(1);
        worker = new Worker(persistenceExecutor.submit(() -> runLoop(claimed, done)), claimed, done);
        if (recoveryEnabled && recoveryScheduler != null) {
            recoveryFuture = recoveryScheduler.scheduleWithFixedDelay(
                    this::recoverRetained, Instant.now().plusSeconds(5), Duration.ofSeconds(5));
        }
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        signal.release();
        if (worker != null) {
            stopWorker(worker);
            worker = null;
        }
        if (recoveryFuture != null) {
            recoveryFuture.cancel(true);
            recoveryFuture = null;
        }
        if (ownsExecutors) {
            persistenceExecutor.shutdown();
            if (recoveryScheduler instanceof ThreadPoolTaskScheduler ownedScheduler) {
                ownedScheduler.shutdown();
            }
        }
        // Best-effort single pass over anything still retained - bounded, never blocks pod exit
        // beyond the small window below.
        drainRetainedOnce(Duration.ofSeconds(5));
    }

    private void stopWorker(Worker worker) {
        if (worker.claimed().compareAndSet(false, true)) {
            // The loop never started and now never will.
            worker.future().cancel(false);
            int unsaved = pending.size();
            if (unsaved > 0) {
                meterRegistry.counter("terrakube.executor.structured.output.dropped", "reason", "shutdown").increment(unsaved);
                log.warn("Stopped before the structured-output worker started; {} snapshot(s) were not persisted", unsaved);
            }
            return;
        }
        worker.future().cancel(true);
        try {
            if (!worker.done().await(5, TimeUnit.SECONDS)) {
                log.warn("structured-output worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Monotonic per-job sequence for snapshot ordering / eviction. It doubles as the context patch
     * revision, so a retried or recovered snapshot reuses it and the API ignores it once something
     * newer landed.
     */
    public long nextSequence(String jobId) {
        return ContextRevision.next(jobId);
    }

    /** Record that a snapshot could not be built (serialization failure) - never fails the run. */
    public void dropSerialization() {
        meterRegistry.counter("terrakube.executor.structured.output.dropped", "reason", "serialization").increment();
    }

    // Admission and eviction look at the total size of what is queued and retained, then change it. Reader
    // threads of different jobs submit at the same time, and without this two of them could both see room
    // and both be admitted. Only counting and map updates happen inside, nothing blocks.
    private final Object admissionLock = new Object();

    /** Non-blocking, never-throwing hand-off. Safe to call from a Terraform reader thread. */
    public void submit(StructuredSnapshot snapshot) {
        try {
            Key key = snapshot.key();
            synchronized (admissionLock) {
                // A newer snapshot supersedes anything retained for delayed recovery for this key.
                RetainedSnapshot alreadyRetained = retained.get(key);
                if (alreadyRetained != null && snapshot.getSequence() > alreadyRetained.snapshot.get().getSequence()) {
                    replaceRetained(key, alreadyRetained, snapshot);
                    alreadyRetained.nextAttemptAtEpochMs.set(System.currentTimeMillis());
                }
                if (!pending.containsKey(key) && pending.size() >= capacity) {
                    evictOne(key, "capacity");
                }
                // The snapshot that replaces the one with the same key does not count twice.
                while (queueMaxBytes > 0 && pendingBytesExcept(key) + snapshot.getEstimatedBytes() > queueMaxBytes
                        && evictOne(key, "bytes")) {
                    // evicts until it fits or nothing else is left: a single snapshot is always accepted
                }
                pending.put(key, snapshot);
            }
            signal.release();
        } catch (Throwable t) {
            log.warn("Dropping structured-output snapshot for job {} step {}: {}",
                    snapshot.getJobId(), snapshot.getStepId(), t.toString());
        }
    }

    /** Blocks up to {@code timeout} for the queue to empty. Returns false on timeout (caller warns). */
    public boolean awaitDrain(Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        synchronized (drainLock) {
            while (!pending.isEmpty() || persisting) {
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0) {
                    return false;
                }
                try {
                    drainLock.wait(Math.min(remainingMs, 100));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    int queueDepth() {
        return pending.size();
    }

    int retainedDepth() {
        return retained.size();
    }

    long pendingBytes() {
        return pendingBytesExcept(null);
    }

    private long pendingBytesExcept(Key except) {
        long bytes = 0;
        for (Map.Entry<Key, StructuredSnapshot> entry : pending.entrySet()) {
            if (!entry.getKey().equals(except)) {
                bytes += entry.getValue().getEstimatedBytes();
            }
        }
        return bytes;
    }

    private long retainedBytes() {
        long bytes = 0;
        for (RetainedSnapshot entry : retained.values()) {
            bytes += entry.snapshot.get().getEstimatedBytes();
        }
        return bytes;
    }

    /** @return whether a snapshot was evicted. */
    private boolean evictOne(Key incoming, String reason) {
        Map.Entry<Key, StructuredSnapshot> victim = null;
        int victimRank = Integer.MIN_VALUE;
        for (Map.Entry<Key, StructuredSnapshot> candidate : pending.entrySet()) {
            if (candidate.getKey().equals(incoming)) {
                continue; // it is replaced by the incoming snapshot, not evicted
            }
            int rank = evictionRank(candidate, incoming);
            if (victim == null || rank > victimRank
                    || (rank == victimRank && candidate.getValue().getSequence() < victim.getValue().getSequence())) {
                victim = candidate;
                victimRank = rank;
            }
        }
        if (victim != null && pending.remove(victim.getKey(), victim.getValue())) {
            meterRegistry.counter("terrakube.executor.structured.output.dropped", "reason", reason).increment();
            log.warn("Structured-output queue full (limit by {}); dropped a {} snapshot for job {} step {}",
                    reason, victim.getValue().isFinalSnapshot() ? "final" : "progress",
                    victim.getKey().jobId(), victim.getKey().stepId());
            return true;
        }
        return false;
    }

    // Higher rank = better eviction candidate: prefer non-final over final, then same job/step.
    private int evictionRank(Map.Entry<Key, StructuredSnapshot> candidate, Key incoming) {
        int rank = 0;
        if (!candidate.getValue().isFinalSnapshot()) {
            rank += 2;
        }
        if (candidate.getKey().jobId().equals(incoming.jobId())
                && candidate.getKey().stepId().equals(incoming.stepId())) {
            rank += 1;
        }
        return rank;
    }

    private void runLoop(AtomicBoolean claimed, CountDownLatch done) {
        if (!claimed.compareAndSet(false, true)) {
            return; // stop() came first
        }
        try {
            while (running) {
                try {
                    signal.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                signal.drainPermits();
                drainOnce();
            }
            drainOnce();
        } finally {
            done.countDown();
        }
    }

    private void drainOnce() {
        for (Key key : new ArrayList<>(pending.keySet())) {
            // Mark in-flight before removing, so awaitDrain never sees an empty queue while this
            // snapshot is still unpersisted.
            persisting = true;
            StructuredSnapshot snapshot = pending.remove(key);
            if (snapshot == null) {
                persisting = false;
                continue;
            }
            try {
                afterDequeue.run();
                persistWithRetry(snapshot);
            } catch (Throwable t) {
                log.warn("structured-output worker skipped a snapshot for job {} step {}: {}",
                        snapshot.getJobId(), snapshot.getStepId(), t.toString());
            } finally {
                persisting = false;
            }
        }
        synchronized (drainLock) {
            drainLock.notifyAll();
        }
    }

    private void persistWithRetry(StructuredSnapshot snapshot) {
        long start = System.currentTimeMillis();
        String phase = snapshot.getPhase() == StructuredSnapshot.Phase.PLAN ? "plan" : "apply";
        for (int attempt = 0; attempt < maxAttempts && running; attempt++) {
            if (attempt > 0) {
                sleepBackoff(attempt - 1);
                if (!running) {
                    break;
                }
            }
            if (tryPersist(snapshot, phase)) {
                supersedeRetained(snapshot);
                return;
            }
        }
        meterRegistry.counter("terrakube.executor.structured.output.persist", "outcome", "failure").increment();
        meterRegistry.counter("terrakube.executor.structured.output.persist.failures", "phase", phase).increment();
        log.warn("structured-output persist gave up after {} attempts for job {} step {} phase {} ({} ms elapsed)",
                maxAttempts, snapshot.getJobId(), snapshot.getStepId(), phase, System.currentTimeMillis() - start);
        retain(snapshot);
    }

    private boolean tryPersist(StructuredSnapshot snapshot, String phase) {
        try {
            if (persister.persist(snapshot)) {
                meterRegistry.counter("terrakube.executor.structured.output.persist", "outcome", "success").increment();
                return true;
            }
        } catch (Throwable t) {
            log.warn("structured-output persist threw for job {} step {} phase {}: {}",
                    snapshot.getJobId(), snapshot.getStepId(), phase, t.toString());
        }
        return false;
    }

    private void retain(StructuredSnapshot snapshot) {
        if (!recoveryEnabled) {
            return;
        }
        synchronized (admissionLock) {
            retainLocked(snapshot);
        }
    }

    private void retainLocked(StructuredSnapshot snapshot) {
        Key key = snapshot.key();
        RetainedSnapshot existing = retained.get(key);
        if (existing != null) {
            if (snapshot.getSequence() >= existing.snapshot.get().getSequence()) {
                replaceRetained(key, existing, snapshot);
            }
            return;
        }
        if (retained.size() >= recoveryMaxRetained) {
            evictRetained(null);
        }
        while (recoveryMaxRetainedBytes > 0 && !retained.isEmpty()
                && retainedBytes() + snapshot.getEstimatedBytes() > recoveryMaxRetainedBytes
                && evictRetained(null)) {
            // evicts until it fits or nothing else is left: a single snapshot is always retained
        }
        log.info("Retaining {} structured snapshot for job {} step {} phase {} for delayed recovery (ts={})",
                snapshot.isFinalSnapshot() ? "final" : "progress", snapshot.getJobId(), snapshot.getStepId(),
                snapshot.getPhase(), snapshot.getCreatedAtEpochMs());
        retained.put(key, new RetainedSnapshot(snapshot, System.currentTimeMillis(), recoveryInitialDelayMs));
    }

    // A newer snapshot for a key that is already retained still has to fit in the byte budget: it can be
    // much larger than the one it replaces, so the others make room, never the snapshot itself.
    private void replaceRetained(Key key, RetainedSnapshot existing, StructuredSnapshot snapshot) {
        existing.snapshot.set(snapshot);
        while (recoveryMaxRetainedBytes > 0 && retained.size() > 1 && retainedBytes() > recoveryMaxRetainedBytes
                && evictRetained(key)) {
            // evicts the others until it fits or only this key is left
        }
    }

    /**
     * @param keep a key that must not be evicted, or null.
     * @return whether a snapshot was evicted.
     */
    private boolean evictRetained(Key keep) {
        int before = retained.size();
        retained.entrySet().stream()
                .filter(e -> !e.getKey().equals(keep))
                // prefer evicting non-final (rank 1) over final (rank 0), then the oldest
                .min(Comparator
                        .<Map.Entry<Key, RetainedSnapshot>>comparingInt(e -> e.getValue().snapshot.get().isFinalSnapshot() ? 1 : 0)
                        .thenComparingLong(e -> e.getValue().firstRetainedAtEpochMs))
                .ifPresent(victim -> {
                    if (retained.remove(victim.getKey(), victim.getValue())) {
                        meterRegistry.counter("terrakube.executor.structured.output.recovery.evictions").increment();
                        log.warn("Recovery retention full ({}); evicted a {} snapshot for job {} step {}",
                                recoveryMaxRetained, victim.getValue().snapshot.get().isFinalSnapshot() ? "final" : "progress",
                                victim.getKey().jobId(), victim.getKey().stepId());
                    }
                });
        return retained.size() < before;
    }

    private void supersedeRetained(StructuredSnapshot persisted) {
        RetainedSnapshot existing = retained.get(persisted.key());
        if (existing != null && persisted.getSequence() >= existing.snapshot.get().getSequence()) {
            retained.remove(persisted.key(), existing);
        }
    }

    // package-private for deterministic testing (production drives it from the scheduled task)
    void recoverRetained() {
        long now = System.currentTimeMillis();
        for (Map.Entry<Key, RetainedSnapshot> entry : new ArrayList<>(retained.entrySet())) {
            RetainedSnapshot held = entry.getValue();
            if (now < held.nextAttemptAtEpochMs.get()) {
                continue;
            }
            if (now - held.firstRetainedAtEpochMs >= recoveryRetentionMs) {
                if (retained.remove(entry.getKey(), held)) {
                    meterRegistry.counter("terrakube.executor.structured.output.recovery.expired").increment();
                    log.warn("Recovery retention expired for job {} step {} phase {} after {} ms",
                            entry.getKey().jobId(), entry.getKey().stepId(), entry.getKey().phase(),
                            now - held.firstRetainedAtEpochMs);
                }
                continue;
            }
            attemptRecovery(entry.getKey(), held, now);
        }
    }

    private void attemptRecovery(Key key, RetainedSnapshot held, long now) {
        StructuredSnapshot snapshot = held.snapshot.get();
        String phase = snapshot.getPhase() == StructuredSnapshot.Phase.PLAN ? "plan" : "apply";
        meterRegistry.counter("terrakube.executor.structured.output.recovery.attempts").increment();
        boolean ok;
        try {
            ok = persister.persist(snapshot);
        } catch (Throwable t) {
            ok = false;
            log.warn("Recovery persist threw for job {} step {} phase {}: {}",
                    snapshot.getJobId(), snapshot.getStepId(), phase, t.toString());
        }
        if (ok) {
            retained.remove(key, held);
            log.info("Recovered structured snapshot for job {} step {} phase {} (retained {} ms, ts={})",
                    snapshot.getJobId(), snapshot.getStepId(), phase, now - held.firstRetainedAtEpochMs,
                    snapshot.getCreatedAtEpochMs());
            return;
        }
        long newDelay = Math.min(recoveryMaxDelayMs, held.currentDelayMs.get() * 2);
        held.currentDelayMs.set(newDelay);
        held.nextAttemptAtEpochMs.set(now + jitter(newDelay));
    }

    private void drainRetainedOnce(Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        for (Map.Entry<Key, RetainedSnapshot> entry : new ArrayList<>(retained.entrySet())) {
            if (System.nanoTime() >= deadline) {
                return;
            }
            try {
                if (persister.persist(entry.getValue().snapshot.get())) {
                    retained.remove(entry.getKey(), entry.getValue());
                }
            } catch (Throwable t) {
                log.warn("Shutdown recovery pass failed for job {} step {}: {}",
                        entry.getKey().jobId(), entry.getKey().stepId(), t.toString());
            }
        }
    }

    private void sleepBackoff(int retryIndex) {
        int shift = Math.min(retryIndex, 20);
        long backoff = Math.min(maxBackoffMs, initialBackoffMs << shift);
        if (backoff <= 0) {
            return;
        }
        try {
            Thread.sleep(backoff);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long jitter(long delayMs) {
        long span = Math.max(1, delayMs / 4);
        return delayMs + ThreadLocalRandom.current().nextLong(-span, span + 1);
    }
}
