package io.terrakube.common.storage;

import java.time.Duration;
import java.util.function.BiFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.retry.RetryException;
import org.springframework.core.retry.RetryListener;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryState;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.core.retry.Retryable;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Bounded retry + Micrometer instrumentation for the single underlying call of a storage backend, shared by
 * the API storage backends and the executor's {@code TerraformState} backends (the executor's http backend
 * does not use it). Tagged by {@code backend} (aws|azure|gcp|local) and {@code operation}, outcome
 * success|failure, like the API's {@code ContextStorageMetrics}. A genuine failure is retried, then thrown as
 * the application's own "storage unavailable" exception instead of silently collapsing into the same result as
 * a real "not found" (#3671). Not-found-vs-error classification stays in each caller, since what "not found"
 * means differs per backend.
 * <p>
 * Each application extends this class with its metric prefix and exception; log lines are written under the
 * subclass's logger.
 */
public abstract class StorageRetrySupport {

    private static final int MAX_ATTEMPTS = 3;

    // Package-private so tests can check the delays without sleeping through them.
    static final RetryPolicy RETRY_POLICY = RetryPolicy.builder()
            .maxRetries(MAX_ATTEMPTS - 1L)
            // 200ms before the second attempt, 500ms before the third.
            .delay(Duration.ofMillis(200))
            .multiplier(2.5)
            // Errors are not retried and propagate unchanged.
            .predicate(Exception.class::isInstance)
            .build();

    private final Logger log = LoggerFactory.getLogger(getClass());
    private final MeterRegistry meterRegistry;
    private final String failuresMetric;
    private final String durationMetric;
    private final BiFunction<String, Throwable, ? extends RuntimeException> unavailable;
    private final RetryTemplate retryTemplate = new RetryTemplate(RETRY_POLICY);

    /**
     * @param meterRegistry where the {@code <metricPrefix>.failures} counter and {@code <metricPrefix>.duration}
     *                      timer are registered
     * @param metricPrefix  e.g. {@code terrakube.api.storage}
     * @param unavailable   builds the exception thrown, from its message and cause, when the call fails after
     *                      every attempt or the backoff is interrupted
     */
    protected StorageRetrySupport(MeterRegistry meterRegistry, String metricPrefix,
            BiFunction<String, Throwable, ? extends RuntimeException> unavailable) {
        this.meterRegistry = meterRegistry;
        this.failuresMetric = metricPrefix + ".failures";
        this.durationMetric = metricPrefix + ".duration";
        this.unavailable = unavailable;
        this.retryTemplate.setRetryListener(new RetryListener() {
            @Override
            public void onRetryableExecution(RetryPolicy retryPolicy, Retryable<?> retryable, RetryState retryState) {
                int attempt = retryState.getExceptions().size();
                if (!retryState.isSuccessful() && attempt < MAX_ATTEMPTS
                        && retryPolicy.shouldRetry(retryState.getLastException())) {
                    log.warn("{} attempt {} failed, retrying: {}", retryable.getName(), attempt,
                            retryState.getLastException().getMessage());
                }
            }

            @Override
            public void onRetryPolicyInterruption(RetryPolicy retryPolicy, Retryable<?> retryable, RetryException exception) {
                ((StorageCall<?>) retryable).interrupted = true;
            }
        });
    }

    @FunctionalInterface
    public interface RetryableCall<T> {
        T call() throws Exception;
    }

    /** One {@link #withRetry} call; the listener marks it when the backoff was interrupted. */
    private static final class StorageCall<T> implements Retryable<T> {

        private final String name;
        private final RetryableCall<T> action;
        private boolean interrupted;

        StorageCall(String name, RetryableCall<T> action) {
            this.name = name;
            this.action = action;
        }

        @Override
        public T execute() throws Exception {
            return action.call();
        }

        @Override
        public String getName() {
            return name;
        }
    }

    public <T> T withRetry(String backend, String operation, RetryableCall<T> action) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "failure";
        StorageCall<T> call = new StorageCall<>(backend + " " + operation, action);
        try {
            T result = retryTemplate.execute(call);
            outcome = "success";
            return result;
        } catch (RetryException e) {
            Throwable lastFailure = e.getCause();
            if (lastFailure instanceof Error error) {
                // Not retried, and timed as "success" as it always was.
                outcome = "success";
                throw error;
            }
            if (call.interrupted) {
                // RetryTemplate restored the interrupt flag; keep the last failure out of getCause() so
                // callers cannot mistake it (e.g. a "not found") for the reason the call stopped.
                InterruptedException interrupted = new InterruptedException(e.getMessage());
                interrupted.addSuppressed(lastFailure);
                throw unavailable.apply(backend + " " + operation + " interrupted during retry backoff", interrupted);
            }
            int attempts = e.getExceptions().size();
            meterRegistry.counter(failuresMetric, "backend", backend, "operation", operation).increment();
            log.error("{} {} failed after {} attempts: {}", backend, operation, attempts, lastFailure.getMessage());
            throw unavailable.apply(backend + " " + operation + " failed after " + attempts + " attempts", lastFailure);
        } finally {
            sample.stop(Timer.builder(durationMetric)
                    .tag("backend", backend)
                    .tag("operation", operation)
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }
}
