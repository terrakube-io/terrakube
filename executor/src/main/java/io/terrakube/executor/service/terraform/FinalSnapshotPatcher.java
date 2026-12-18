package io.terrakube.executor.service.terraform;

import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Patches a final structured-output snapshot into the job context, retrying until it applied or was skipped. */
final class FinalSnapshotPatcher {

    private static final int FINAL_SNAPSHOT_ATTEMPTS = 3;
    // 200ms before the second attempt, 400ms before the third.
    private static final RetryTemplate FINAL_SNAPSHOT_RETRY = new RetryTemplate(RetryPolicy.builder()
            .maxRetries(FINAL_SNAPSHOT_ATTEMPTS - 1L)
            .delay(Duration.ofMillis(200))
            .multiplier(2)
            .predicate(FinalSnapshotNotPersisted.class::isInstance)
            .build());

    /** Tells {@link #FINAL_SNAPSHOT_RETRY} that a final snapshot patch neither applied nor was skipped. */
    private static final class FinalSnapshotNotPersisted extends RuntimeException {
        FinalSnapshotNotPersisted() {
            super(null, null, false, false);
        }
    }

    record Outcome(JobContextService.PatchResult result, int attemptsMade) {
    }

    private FinalSnapshotPatcher() {
    }

    static Outcome patch(JobContextService jobContextService, String organizationId, String jobId, long revision,
                         Map<String, Object> patch) {
        AtomicInteger attemptsMade = new AtomicInteger();
        JobContextService.PatchResult patchResult;
        try {
            patchResult = FINAL_SNAPSHOT_RETRY.invoke(() -> {
                attemptsMade.incrementAndGet();
                JobContextService.PatchResult result = jobContextService.patchContext(organizationId, jobId, revision, patch);
                if (result != JobContextService.PatchResult.APPLIED && result != JobContextService.PatchResult.SKIPPED) {
                    throw new FinalSnapshotNotPersisted();
                }
                return result;
            });
        } catch (FinalSnapshotNotPersisted _) {
            // Attempts exhausted, or interrupted during a backoff (RetryTemplate restored the interrupt flag).
            patchResult = JobContextService.PatchResult.FAILED;
        }
        return new Outcome(patchResult, attemptsMade.get());
    }
}
