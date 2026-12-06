package io.terrakube.executor.plugin.tfstate;

import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.common.storage.StorageRetrySupport;
import org.springframework.stereotype.Component;

/**
 * Shared bounded-retry + Micrometer instrumentation for the single underlying storage call in each
 * {@code TerraformState} backend (plan file read/write, state history write, job output write):
 * {@code terrakube.executor.storage.failures} and {@code terrakube.executor.storage.duration}, with a
 * failure thrown as {@link TerraformStateUnavailableException}. The retry itself is
 * {@link StorageRetrySupport}, shared with the API.
 */
@Component
public class StorageRetryMetrics extends StorageRetrySupport {

    public StorageRetryMetrics(MeterRegistry meterRegistry) {
        super(meterRegistry, "terrakube.executor.storage", TerraformStateUnavailableException::new);
    }
}
