package io.terrakube.api.plugin.logs;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.api.plugin.storage.StepOutputPartsReader;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.terrakube.api.plugin.storage.model.StepOutputStream;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.JobStatus;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Resolves a step's archived log. A terminal step's log is immutable, so small ones are cached
 * (Caffeine) in front of {@link StorageTypeService}; large ones and running steps are handled by the
 * caller. Nothing here opens a database transaction or holds a connection across the storage read.
 */
@Service
@Slf4j
public class StepLogService {

    private final StorageTypeService storage;
    private final StepRepository stepRepository;
    private final LogsProperties properties;
    private final MeterRegistry meterRegistry;
    private final Cache<String, byte[]> cache;

    public StepLogService(StorageTypeService storage, StepRepository stepRepository, LogsProperties properties,
                          MeterRegistry meterRegistry) {
        this.storage = storage;
        this.stepRepository = stepRepository;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.cache = Caffeine.newBuilder()
                .maximumWeight(properties.getCacheMaxWeightBytes())
                .weigher((String k, byte[] v) -> v.length)
                .expireAfterWrite(properties.getCacheTtl())
                .build();
    }

    @Getter
    public static final class StepLog {
        private final byte[] body;          // null when the object is large (caller must stream)
        private final long contentLength;
        private final boolean exists;
        private final boolean terminal;
        // The step ended without its final output, this is what was archived while it ran.
        private final boolean incomplete;

        private StepLog(byte[] body, long contentLength, boolean exists, boolean terminal, boolean incomplete) {
            this.body = body;
            this.contentLength = contentLength;
            this.exists = exists;
            this.terminal = terminal;
            this.incomplete = incomplete;
        }

        public static StepLog missing() {
            return new StepLog(null, -1L, false, false, false);
        }

        public static StepLog cached(byte[] body) {
            return new StepLog(body, body.length, true, true, false);
        }

        public static StepLog streamable(long contentLength) {
            return new StepLog(null, contentLength, true, true, false);
        }

        public static StepLog incompleteCached(byte[] body) {
            return new StepLog(body, body.length, true, true, true);
        }

        public static StepLog incompleteStreamable(long contentLength) {
            return new StepLog(null, contentLength, true, true, true);
        }
    }

    /**
     * The step's status, or empty when the id is not a known step (or not a UUID at all - the
     * {@code /tfoutput} endpoint has always allowed path-based access with arbitrary ids).
     */
    private Optional<JobStatus> stepStatus(String stepId) {
        try {
            return stepRepository.findById(UUID.fromString(stepId)).map(step -> step.getStatus());
        } catch (IllegalArgumentException notAUuid) {
            return Optional.empty();
        }
    }

    public StepLog resolve(String organizationId, String jobId, String stepId) {
        Optional<JobStatus> status = stepStatus(stepId);

        // A step that is running or about to run streams to Redis - the caller serves that live
        // path instead of a half-written or absent archived object.
        if (status.filter(s -> s == JobStatus.running || s == JobStatus.pending).isPresent()) {
            return StepLog.missing();
        }

        boolean terminal = status
                .map(s -> s == JobStatus.completed || s == JobStatus.failed || s == JobStatus.cancelled
                        || s == JobStatus.rejected)
                .orElse(false);

        String key = cacheKey(organizationId, jobId, stepId);
        byte[] hit = cache.getIfPresent(key);
        if (hit != null) {
            return StepLog.cached(hit);
        }
        try (StepOutputStream out = storage.getStepOutputStream(organizationId, jobId, stepId, null)) {
            if (!out.isExists()) {
                return terminal ? resolveArchivedParts(organizationId, jobId, stepId) : StepLog.missing();
            }
            long len = out.getContentLength();
            if (len >= 0 && len <= properties.getCacheableMaxObjectBytes()) {
                byte[] body = StreamUtils.copyToByteArray(out.getContent());
                if (terminal) {
                    cache.put(key, body);
                }
                return StepLog.cached(body);
            }
            return StepLog.streamable(len);
        } catch (IOException | RuntimeException e) {
            meterRegistry.counter("terrakube.api.step.log.storage.failures").increment();
            log.warn("Failed reading step log {}: {}", key, e.getMessage());
            throw new StepLogUnavailableException("step log read failed for " + key, e);
        }
    }

    /**
     * A step that ended with no final output (its executor died) may still have the parts the executor
     * archived while it ran. They are served as they are, marked incomplete, and never cached: they are not
     * the step's output, only the part of it that was saved.
     */
    private StepLog resolveArchivedParts(String organizationId, String jobId, String stepId) throws IOException {
        List<StepOutputPart> listed = StepOutputPartsReader.contiguous(storage.listStepOutputParts(organizationId, jobId, stepId));
        long total = StepOutputPartsReader.totalSize(listed);
        if (total <= 0) {
            return StepLog.missing();
        }
        if (total > properties.getCacheableMaxObjectBytes()) {
            return StepLog.incompleteStreamable(total);
        }
        try (StepOutputStream parts = StepOutputPartsReader.open(storage, organizationId, jobId, stepId, null, listed)) {
            if (!parts.isExists()) {
                return StepLog.missing();
            }
            return StepLog.incompleteCached(StreamUtils.copyToByteArray(parts.getContent()));
        }
    }

    public StepOutputStream openStream(String organizationId, String jobId, String stepId, ByteRange range) {
        return openStream(organizationId, jobId, stepId, range, false);
    }

    public StepOutputStream openStream(String organizationId, String jobId, String stepId, ByteRange range, boolean fromParts) {
        if (fromParts) {
            return StepOutputPartsReader.open(storage, organizationId, jobId, stepId, range);
        }
        return storage.getStepOutputStream(organizationId, jobId, stepId, range);
    }

    private String cacheKey(String org, String job, String step) {
        return org + "/" + job + "/" + step;
    }
}
