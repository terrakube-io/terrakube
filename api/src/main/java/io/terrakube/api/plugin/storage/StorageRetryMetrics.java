package io.terrakube.api.plugin.storage;

import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.common.storage.StorageRetrySupport;
import org.springframework.stereotype.Component;

/**
 * Shared bounded retry + Micrometer instrumentation for the four storage backends
 * (AWS/Azure/GCP/Local): {@code terrakube.api.storage.failures} and {@code terrakube.api.storage.duration},
 * with a failure thrown as {@link StorageUnavailableException}. The retry itself is
 * {@link StorageRetrySupport}, shared with the executor.
 */
@Component
public class StorageRetryMetrics extends StorageRetrySupport {

    public StorageRetryMetrics(MeterRegistry meterRegistry) {
        super(meterRegistry, "terrakube.api.storage", StorageUnavailableException::new);
    }
}
