package io.terrakube.executor.service.opa;

import io.terrakube.executor.plugin.tfstate.BinaryCacheFileSupport;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.service.common.BinaryPlatformUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Service
public class OpaBinaryService {

    private static final String DEFAULT_OPA_VERSION = "1.20.2";
    private static final String REDIS_OPA_UPLOAD_LOCK_PREFIX = "opa-binary-uploading:";
    private static final Duration REDIS_OPA_UPLOAD_LOCK_TTL = Duration.ofSeconds(120);

    private final TerraformState terraformState;
    private final RedisTemplate<String, Object> redisTemplate;
    private final String defaultOpaVersion;
    // In-process lock per <version>/<os>_<arch>: policy sets are evaluated in parallel and must not
    // download or stage the same binary at the same time (#4075). Keys come from validated versions only.
    private final ConcurrentHashMap<String, ReentrantLock> binaryLocks = new ConcurrentHashMap<>();

    @Autowired
    public OpaBinaryService(
            TerraformState terraformState,
            @Autowired(required = false) RedisTemplate<String, Object> redisTemplate,
            @Value("${io.terrakube.executor.opa.default-version:1.20.2}") String defaultOpaVersion) {
        this.terraformState = terraformState;
        this.redisTemplate = redisTemplate;
        this.defaultOpaVersion = (defaultOpaVersion != null && !defaultOpaVersion.isBlank())
                ? defaultOpaVersion.trim()
                : DEFAULT_OPA_VERSION;
    }

    public OpaBinaryService(TerraformState terraformState, RedisTemplate<String, Object> redisTemplate) {
        this(terraformState, redisTemplate, DEFAULT_OPA_VERSION);
    }

    public String normalizeAndValidateVersion(String version) {
        return BinaryPlatformUtils.normalizeAndValidateVersion(
                version, this.defaultOpaVersion, DEFAULT_OPA_VERSION, "OPA");
    }

    public static String resolveArchitecture() {
        return BinaryPlatformUtils.resolveArchitecture();
    }

    public static String resolveOs() {
        return BinaryPlatformUtils.resolveOs();
    }

    public static String getOpaBinaryFilename(String os, String arch) {
        String extension = "windows".equals(os) ? ".exe" : "";
        return String.format("opa_%s_%s%s", os, arch, extension);
    }

    public File getOpaBinary(String version) {
        String effectiveVersion = normalizeAndValidateVersion(version);
        String os = resolveOs();
        String arch = resolveArchitecture();
        String binaryFileName = "windows".equals(os) ? "opa.exe" : "opa";

        // 1. Local Cache: ~/.terrakube/bin/opa/<version>/<os>_<arch>/opa
        String userHome = FileUtils.getUserDirectoryPath();
        String localCachePath = String.format("%s/.terrakube/bin/opa/%s/%s_%s/%s", userHome, effectiveVersion, os, arch, binaryFileName);
        File localBinary = new File(FilenameUtils.separatorsToSystem(localCachePath));

        if (localBinary.exists() && localBinary.canExecute()) {
            log.info("Found cached OPA binary locally: {}", localBinary.getAbsolutePath());
            return localBinary;
        }

        ReentrantLock lock = binaryLocks.computeIfAbsent(
                effectiveVersion + "/" + os + "_" + arch, key -> new ReentrantLock());
        boolean downloadedFromUpstream = false;
        lock.lock();
        try {
            // Another thread may have finished while this one waited for the lock
            if (localBinary.exists() && localBinary.canExecute()) {
                log.info("Found cached OPA binary locally: {}", localBinary.getAbsolutePath());
                return localBinary;
            }

            // Ensure parent directory exists
            try {
                FileUtils.forceMkdirParent(localBinary);
            } catch (IOException e) {
                log.warn("Failed to create directory for OPA binary: {}", e.getMessage());
            }

            // 2. Cloud Storage Cache
            log.info("Attempting to download OPA binary version {} ({}_{}) from cloud storage", effectiveVersion, os, arch);
            if (terraformState.downloadOpaBinary(effectiveVersion, os, arch, localBinary)) {
                if (localBinary.setExecutable(true, true)) {
                    log.info("Restored OPA binary version {} from cloud storage", effectiveVersion);
                    return localBinary;
                }
            }

            // 3. Upstream Download (staged in a temp file and moved into place atomically)
            log.info("Downloading OPA binary version {} ({}_{}) from upstream", effectiveVersion, os, arch);
            downloadUpstreamOpaBinary(effectiveVersion, os, arch, localBinary);
            downloadedFromUpstream = true;
        } finally {
            lock.unlock();
        }

        if (downloadedFromUpstream) {
            // Advisory upload to cloud storage, outside the local lock so other threads can start evaluating
            uploadOpaBinaryWithLock(effectiveVersion, os, arch, localBinary);
        }

        return localBinary;
    }

    private void downloadUpstreamOpaBinary(String version, String os, String arch, File targetFile) {
        String downloadName = getOpaBinaryFilename(os, arch);
        String primaryUrl = String.format("https://openpolicyagent.org/downloads/v%s/%s", version, downloadName);
        String fallbackUrl = String.format("https://github.com/open-policy-agent/opa/releases/download/v%s/%s", version, downloadName);

        try {
            log.info("Downloading OPA from {}", primaryUrl);
            downloadAndPublish(primaryUrl, targetFile);
            return;
        } catch (Exception e) {
            log.warn("Failed to download OPA from primary URL ({}): {}. Trying fallback URL.", primaryUrl, e.getMessage());
        }

        try {
            log.info("Downloading OPA from fallback {}", fallbackUrl);
            downloadAndPublish(fallbackUrl, targetFile);
        } catch (Exception e) {
            log.error("Failed to download OPA from fallback URL ({}): {}", fallbackUrl, e.getMessage(), e);
            throw new IllegalStateException("Failed to download OPA binary for version " + version, e);
        }
    }

    /**
     * Download to a sibling temp file, mark it executable and atomically move it to {@code targetFile}, so a
     * partially written binary is never visible (or executed) at the final path.
     */
    private void downloadAndPublish(String url, File targetFile) throws IOException {
        Path tempFile = null;
        try {
            tempFile = BinaryCacheFileSupport.prepareTempTarget(targetFile);
            downloadToFile(URI.create(url).toURL(), tempFile.toFile());
            BinaryCacheFileSupport.finalizeDownloadedBinary(tempFile, targetFile, "OPA");
            if (!targetFile.canExecute()) {
                throw new IOException("Downloaded OPA binary is not executable: " + targetFile.getAbsolutePath());
            }
        } finally {
            BinaryCacheFileSupport.deleteQuietly(tempFile);
        }
    }

    // Package-private so tests can replace the network call
    void downloadToFile(URL url, File destination) throws IOException {
        FileUtils.copyURLToFile(url, destination, 30000, 60000);
    }

    private void uploadOpaBinaryWithLock(String version, String os, String arch, File binaryFile) {
        String lockKey = REDIS_OPA_UPLOAD_LOCK_PREFIX + version + ":" + os + "_" + arch;
        boolean acquiredLock = false;

        try {
            if (redisTemplate != null && redisTemplate.opsForValue() != null) {
                Boolean setSuccess = redisTemplate.opsForValue().setIfAbsent(lockKey, "locked", REDIS_OPA_UPLOAD_LOCK_TTL);
                acquiredLock = Boolean.TRUE.equals(setSuccess);
            } else {
                // If Redis is not configured, still upload
                acquiredLock = true;
            }
        } catch (Exception e) {
            log.warn("Redis advisory lock check failed for OPA upload (fail-open): {}", e.getMessage());
            acquiredLock = true;
        }

        if (acquiredLock) {
            log.info("Acquired advisory lock [{}]. Uploading OPA binary to cloud storage", lockKey);
            try {
                terraformState.saveOpaBinary(version, os, arch, binaryFile);
            } catch (Exception e) {
                log.warn("Failed to save OPA binary to cloud storage: {}", e.getMessage());
            }
        } else {
            log.info("Advisory lock [{}] held by another runner. Skipping upload to cloud storage", lockKey);
        }
    }
}
