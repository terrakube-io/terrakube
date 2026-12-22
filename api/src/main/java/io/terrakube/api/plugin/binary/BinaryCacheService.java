package io.terrakube.api.plugin.binary;

import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClientRequest;
import reactor.netty.http.client.HttpClientResponse;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Trusted API-side binary cache coordinator. Strictly validates coordinates, deduplicates concurrent
 * upstream downloads via Quartz, enforces upstream SHA-256 checksums, and issues read-only
 * presigned download URLs (or falls back to API streaming) for zero-secret executors.
 */
@Slf4j
@Service
public class BinaryCacheService {

    public static final Set<String> ALLOWED_TOOLS = Set.of("terraform", "tofu", "opa", "infracost");
    public static final Set<String> ALLOWED_OS = Set.of("linux");
    public static final Set<String> SUPPORTED_OS_VALUES = Set.of("linux", "darwin", "windows");
    public static final Set<String> ALLOWED_ARCH = Set.of("amd64", "arm64");
    private static final Pattern STRICT_SEMVER = Pattern.compile("^[0-9]+\\.[0-9]+\\.[0-9]+(-[A-Za-z0-9.]+)?$");
    private static final Pattern SHA256_HEX = Pattern.compile("\\b([a-fA-F0-9]{64})\\b");

    private static final long DEFAULT_MAX_ARCHIVE_BYTES = 268_435_456L;
    private static final long DEFAULT_MAX_CHECKSUM_BYTES = 1_048_576L;
    private static final long DEFAULT_MAX_EXTRACTED_BYTES = 536_870_912L;
    private static final int MAX_ARCHIVE_ENTRIES = 1000;
    private static final int MAX_LOCAL_CACHE_ENTRIES = 4096;

    private static final String QUARTZ_GROUP = "binary-cache";
    private static final String REDIS_FAILURE_PREFIX = "binary-cache-failed:";
    private static final String REDIS_MISS_PREFIX = "binary-cache-misses:";
    private static final String REDIS_INFLIGHT_PREFIX = "binary-cache-inflight:";

    private static final String DEFAULT_TERRAFORM_BASE_URL = "https://releases.hashicorp.com/terraform";
    private static final String DEFAULT_TOFU_BASE_URL = "https://github.com/opentofu/opentofu/releases/download";
    private static final String DEFAULT_OPA_BASE_URL = "https://openpolicyagent.org/downloads";
    private static final String DEFAULT_OPA_FALLBACK_BASE_URL = "https://github.com/open-policy-agent/opa/releases/download";
    private static final String DEFAULT_INFRACOST_BASE_URL = "https://github.com/infracost/infracost/releases/download";

    public record Coordinates(String tool, String version, String os, String arch) {
        String key() { return tool + "/" + version + "/" + os + "_" + arch + "/" + tool; }

        public String quartzJobName() {
            return "binary-cache:" + tool + ":" + version + ":" + os + ":" + arch;
        }

        public String failureKey() {
            return REDIS_FAILURE_PREFIX + tool + ":" + version + ":" + os + ":" + arch;
        }

        public String inflightKey() {
            return REDIS_INFLIGHT_PREFIX + tool + ":" + version + ":" + os + ":" + arch;
        }

        public String contentApiPath() {
            return String.format("/api/v1/internal/binaries/%s/%s/%s/%s/content", tool, version, os, arch);
        }
    }

    private static final class LocalMissCounter {
        private final Set<Coordinates> requested = ConcurrentHashMap.newKeySet();
        private final Instant expiresAt;

        LocalMissCounter(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        boolean isExpired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    private record LocalFailureEntry(String error, Instant expiresAt) {
        boolean isExpired(Instant now) {
            return now.isAfter(expiresAt);
        }
    }

    public record BinaryCacheStatus(
            String status,
            String downloadUrl,
            String sha256,
            String fallbackApiPath,
            Integer retryAfterSeconds,
            String error) {
    }

    private final StorageTypeService storageTypeService;
    private final Scheduler scheduler;
    private final StringRedisTemplate redisTemplate;
    private final WebClient webClient;
    private final ExecutorService downloadExecutor;
    private final Set<String> inFlightDownloads = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Integer, LocalMissCounter> localMissCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalFailureEntry> localFailureCache = new ConcurrentHashMap<>();
    private final Set<String> allowedOs;
    private final boolean blockPrivateRedirects;
    private final long maxArchiveBytes;
    private final long maxChecksumBytes;
    private final long maxExtractedBytes;
    private final int maxMissesPerJob;
    private final Duration failureTtl;
    private final Duration presignedUrlTtl;
    private final int retryAfterSeconds;
    private final Duration downloadTimeout;
    private final String terraformBaseUrl;
    private final String tofuBaseUrl;
    private final String opaBaseUrl;
    private final String infracostBaseUrl;

    @Autowired
    public BinaryCacheService(
            StorageTypeService storageTypeService,
            @Autowired(required = false) Scheduler scheduler,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            ObjectProvider<WebClient.Builder> webClientBuilderProvider,
            @Value("${io.terrakube.binary-cache.max-misses-per-job:5}") int maxMissesPerJob,
            @Value("${io.terrakube.binary-cache.max-concurrent-downloads:3}") int maxConcurrentDownloads,
            @Value("${io.terrakube.binary-cache.max-queued-downloads:32}") int maxQueuedDownloads,
            @Value("${io.terrakube.binary-cache.failure-ttl-seconds:60}") long failureTtlSeconds,
            @Value("${io.terrakube.binary-cache.presigned-url-ttl-seconds:900}") long presignedUrlTtlSeconds,
            @Value("${io.terrakube.binary-cache.retry-after-seconds:5}") int retryAfterSeconds,
            @Value("${io.terrakube.binary-cache.download-timeout-seconds:120}") long downloadTimeoutSeconds,
            @Value("${io.terrakube.binary-cache.allowed-os:linux}") String allowedOsCsv,
            @Value("${io.terrakube.binary-cache.block-private-redirects:true}") boolean blockPrivateRedirects,
            @Value("${io.terrakube.binary-cache.max-archive-bytes:" + DEFAULT_MAX_ARCHIVE_BYTES + "}") long maxArchiveBytes,
            @Value("${io.terrakube.binary-cache.max-checksum-bytes:" + DEFAULT_MAX_CHECKSUM_BYTES + "}") long maxChecksumBytes,
            @Value("${io.terrakube.binary-cache.max-extracted-bytes:" + DEFAULT_MAX_EXTRACTED_BYTES + "}") long maxExtractedBytes,
            @Value("${io.terrakube.binary-cache.terraform-base-url:" + DEFAULT_TERRAFORM_BASE_URL + "}") String terraformBaseUrl,
            @Value("${io.terrakube.binary-cache.tofu-base-url:" + DEFAULT_TOFU_BASE_URL + "}") String tofuBaseUrl,
            @Value("${io.terrakube.binary-cache.opa-base-url:" + DEFAULT_OPA_BASE_URL + "}") String opaBaseUrl,
            @Value("${io.terrakube.binary-cache.infracost-base-url:" + DEFAULT_INFRACOST_BASE_URL + "}") String infracostBaseUrl) {
        this(
                storageTypeService,
                scheduler,
                redisTemplate,
                webClientBuilderProvider != null ? webClientBuilderProvider.getIfAvailable(WebClient::builder) : WebClient.builder(),
                maxMissesPerJob,
                maxConcurrentDownloads,
                maxQueuedDownloads,
                failureTtlSeconds,
                presignedUrlTtlSeconds,
                retryAfterSeconds,
                downloadTimeoutSeconds,
                allowedOsCsv,
                blockPrivateRedirects,
                maxArchiveBytes,
                maxChecksumBytes,
                maxExtractedBytes,
                terraformBaseUrl,
                tofuBaseUrl,
                opaBaseUrl,
                infracostBaseUrl);
    }

    public BinaryCacheService(
            StorageTypeService storageTypeService,
            Scheduler scheduler,
            StringRedisTemplate redisTemplate,
            WebClient.Builder webClientBuilder,
            int maxMissesPerJob,
            int maxConcurrentDownloads,
            long failureTtlSeconds,
            long presignedUrlTtlSeconds,
            int retryAfterSeconds,
            long downloadTimeoutSeconds,
            String terraformBaseUrl,
            String tofuBaseUrl,
            String opaBaseUrl,
            String infracostBaseUrl) {
        this(
                storageTypeService,
                scheduler,
                redisTemplate,
                webClientBuilder,
                maxMissesPerJob,
                maxConcurrentDownloads,
                32,
                failureTtlSeconds,
                presignedUrlTtlSeconds,
                retryAfterSeconds,
                downloadTimeoutSeconds,
                "linux",
                true,
                DEFAULT_MAX_ARCHIVE_BYTES,
                DEFAULT_MAX_CHECKSUM_BYTES,
                DEFAULT_MAX_EXTRACTED_BYTES,
                terraformBaseUrl,
                tofuBaseUrl,
                opaBaseUrl,
                infracostBaseUrl);
    }

    BinaryCacheService(
            StorageTypeService storageTypeService,
            Scheduler scheduler,
            StringRedisTemplate redisTemplate,
            WebClient.Builder webClientBuilder,
            int maxMissesPerJob,
            int maxConcurrentDownloads,
            int maxQueuedDownloads,
            long failureTtlSeconds,
            long presignedUrlTtlSeconds,
            int retryAfterSeconds,
            long downloadTimeoutSeconds,
            String allowedOsCsv,
            boolean blockPrivateRedirects,
            long maxArchiveBytes,
            long maxChecksumBytes,
            long maxExtractedBytes,
            String terraformBaseUrl,
            String tofuBaseUrl,
            String opaBaseUrl,
            String infracostBaseUrl) {
        this.storageTypeService = storageTypeService;
        this.scheduler = scheduler;
        this.redisTemplate = redisTemplate;
        this.downloadTimeout = Duration.ofSeconds(Math.max(10L, downloadTimeoutSeconds));
        this.allowedOs = parseAllowedOs(allowedOsCsv);
        this.blockPrivateRedirects = blockPrivateRedirects;
        this.maxArchiveBytes = Math.max(1L, maxArchiveBytes);
        this.maxChecksumBytes = Math.max(1L, maxChecksumBytes);
        this.maxExtractedBytes = Math.max(1L, maxExtractedBytes);
        WebClient.Builder builder = webClientBuilder != null ? webClientBuilder.clone() : WebClient.builder();
        this.webClient = builder
                .clientConnector(ReactorNettyWebClientFactory.safeRedirectingConnector(
                        this.downloadTimeout, this::isSafeRedirect))
                .build();
        int poolSize = Math.max(1, maxConcurrentDownloads);
        int queueCapacity = Math.max(1, maxQueuedDownloads);
        AtomicInteger threadIndex = new AtomicInteger(1);
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "binary-cache-download-" + threadIndex.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        this.downloadExecutor = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                threadFactory);
        this.maxMissesPerJob = Math.max(1, maxMissesPerJob);
        this.failureTtl = Duration.ofSeconds(Math.max(1L, failureTtlSeconds));
        this.presignedUrlTtl = Duration.ofSeconds(Math.max(1L, presignedUrlTtlSeconds));
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        this.terraformBaseUrl = stripTrailingSlash(terraformBaseUrl);
        this.tofuBaseUrl = stripTrailingSlash(tofuBaseUrl);
        this.opaBaseUrl = stripTrailingSlash(opaBaseUrl);
        this.infracostBaseUrl = stripTrailingSlash(infracostBaseUrl);
    }

    @PreDestroy
    public void shutdown() {
        downloadExecutor.shutdownNow();
    }

    public static Coordinates validateAndNormalize(String rawTool, String rawVersion, String rawOs, String rawArch) {
        return validateAndNormalizeWithOsAllowlist(rawTool, rawVersion, rawOs, rawArch, ALLOWED_OS);
    }

    public Coordinates validateAndNormalizeCoordinates(String rawTool, String rawVersion, String rawOs, String rawArch) {
        return validateAndNormalizeWithOsAllowlist(rawTool, rawVersion, rawOs, rawArch, allowedOs);
    }

    private static Coordinates validateAndNormalizeWithOsAllowlist(
            String rawTool, String rawVersion, String rawOs, String rawArch, Set<String> osAllowlist) {
        String tool = rawTool == null ? "" : rawTool.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TOOLS.contains(tool)) {
            throw new IllegalArgumentException("Unsupported binary tool: " + rawTool);
        }
        String os = rawOs == null ? "" : rawOs.trim().toLowerCase(Locale.ROOT);
        if (!osAllowlist.contains(os)) {
            throw new IllegalArgumentException("Unsupported binary os: " + rawOs);
        }
        String arch = rawArch == null ? "" : rawArch.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_ARCH.contains(arch)) {
            throw new IllegalArgumentException("Unsupported binary arch: " + rawArch);
        }
        String version = rawVersion == null ? "" : rawVersion.trim();
        if (version.startsWith("v")) {
            version = version.substring(1);
        }
        if (version.length() > 128 || !STRICT_SEMVER.matcher(version).matches()) {
            throw new IllegalArgumentException("Invalid semantic version: " + rawVersion);
        }
        return new Coordinates(tool, version, os, arch);
    }

    private static Set<String> parseAllowedOs(String allowedOsCsv) {
        if (allowedOsCsv == null || allowedOsCsv.isBlank()) {
            return ALLOWED_OS;
        }
        Set<String> parsed = new LinkedHashSet<>();
        Arrays.stream(allowedOsCsv.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .forEach(os -> {
                    if (!SUPPORTED_OS_VALUES.contains(os)) {
                        throw new IllegalArgumentException("Unsupported configured allowed-os value: " + os);
                    }
                    parsed.add(os);
                });
        return parsed.isEmpty() ? ALLOWED_OS : Set.copyOf(parsed);
    }

    @Autowired BinaryInventory inventory;

    Optional<String> trusted(Coordinates c) {
        return inventory.find(c).filter(BinaryInventory.Entry::ready).map(BinaryInventory.Entry::digest);
    }

    private BinaryCacheStatus readyStatus(Coordinates coords, String checksum, boolean forceStreaming) {
        Optional<PresignedUrl> downloadUrl = forceStreaming
                ? Optional.empty()
                : storageTypeService.generateBinaryDownloadUrl(
                        coords.tool(), coords.version(), coords.os(), coords.arch(), presignedUrlTtl);
        return new BinaryCacheStatus(
                "READY",
                downloadUrl.map(PresignedUrl::url).orElse(null),
                checksum,
                coords.contentApiPath(),
                null,
                null);
    }

    public BinaryCacheStatus ensureBinary(int jobId, String rawTool, String rawVersion, String rawOs, String rawArch, boolean forceStreaming) {
        Coordinates coords = validateAndNormalizeCoordinates(rawTool, rawVersion, rawOs, rawArch);
        String state = inventory.initializationState();
        if ("failed".equals(state)) {
            return new BinaryCacheStatus("FAILED", null, null, null, null,
                    "Binary inventory import failed. Check API logs and storage access before retrying.");
        }
        if (!"done".equals(state)) {
            return new BinaryCacheStatus("DOWNLOADING", null, null, coords.contentApiPath(), retryAfterSeconds, null);
        }
        var entry = inventory.find(coords).filter(BinaryInventory.Entry::ready);
        if (entry.isPresent()) {
            Optional<String> identity;
            try {
                identity = storageTypeService.binaryIdentity(coords.key());
            } catch (RuntimeException failure) {
                log.warn("Cannot check binary {} ({})", coords.key(), failure.getClass().getSimpleName());
                return new BinaryCacheStatus("FAILED", null, null, null, null, "Binary storage metadata unavailable");
            }
            if (identity.isEmpty()) {
                inventory.markForRepair(entry.get());
                // Use the same rate limits, deduplication and verification as a cache miss.
            } else {
                return readyStatus(coords, entry.get().digest(), forceStreaming);
            }
        }

        String cachedFailure = getCachedFailure(coords.failureKey());
        if (cachedFailure != null) {
            return new BinaryCacheStatus("FAILED", null, null, null, null, "Binary verification or download failed");
        }

        JobKey jobKey = JobKey.jobKey(coords.quartzJobName(), QUARTZ_GROUP);
        if (isDownloadInFlight(coords, jobKey)) {
            return new BinaryCacheStatus("DOWNLOADING", null, null, coords.contentApiPath(), retryAfterSeconds, null);
        }

        enforceJobMissRateLimit(jobId, coords);

        if (scheduler != null) {
            scheduleDownloadJob(jobKey, coords);
        } else {
            submitDownloadAsync(coords.tool(), coords.version(), coords.os(), coords.arch());
        }
        return new BinaryCacheStatus("DOWNLOADING", null, null, coords.contentApiPath(), retryAfterSeconds, null);
    }

    void warm(java.util.Iterator<Coordinates> candidates) throws InterruptedException {
        var active = new java.util.HashSet<String>();
        var pool = (ThreadPoolExecutor) downloadExecutor;
        while (candidates.hasNext() || !active.isEmpty()) {
            if (pool.isShutdown()) return;
            active.retainAll(inFlightDownloads);
            if (active.size() >= 3 || !pool.getQueue().isEmpty() || !candidates.hasNext()) {
                if (!active.isEmpty() || candidates.hasNext()) Thread.sleep(250);
                continue;
            }
            var c = candidates.next();
            if (inventory.find(c).isPresent() || isDownloadInFlight(c, JobKey.jobKey(c.quartzJobName(), QUARTZ_GROUP))
                    || getCachedFailure(c.failureKey()) != null) continue;
            submitDownloadAsync(c.tool(), c.version(), c.os(), c.arch());
            active.add(c.quartzJobName());
        }
    }

    public void submitDownloadAsync(String rawTool, String rawVersion, String rawOs, String rawArch) {
        Coordinates coords = validateAndNormalizeCoordinates(rawTool, rawVersion, rawOs, rawArch);
        if (trusted(coords).isPresent() || !inventory.initialized()) {
            return;
        }
        String key = coords.quartzJobName();
        if (!inFlightDownloads.add(key)) {
            return;
        }
        try {
            if (!acquire(coords)) {
                inFlightDownloads.remove(key);
                return;
            }
            downloadExecutor.execute(() -> {
                try {
                    downloadUnderLease(coords);
                } finally {
                    clearInFlight(coords);
                }
            });
        } catch (RejectedExecutionException e) {
            clearInFlight(coords);
            log.warn("Binary download queue is full for {}; caller will retry on next poll", key);
        } catch (RuntimeException failure) {
            clearInFlight(coords);
            throw failure;
        }
    }

    public void downloadAndCache(String rawTool, String rawVersion, String rawOs, String rawArch) {
        Coordinates coords = validateAndNormalizeCoordinates(rawTool, rawVersion, rawOs, rawArch);
        if (!inFlightDownloads.add(coords.quartzJobName())) return;
        try {
            if (acquire(coords)) downloadUnderLease(coords);
        } finally {
            clearInFlight(coords);
        }
    }

    private void downloadUnderLease(Coordinates coords) {
        if (trusted(coords).isPresent() || !inventory.initialized()) return;
        Path workDir = null;
        try {
            if (inventory.establish(coords)) return;
            workDir = Files.createTempDirectory("terrakube-binary-cache-");
            Path extractedBinary = switch (coords.tool()) {
                case "terraform" -> downloadVerifyAndExtractZip(coords, terraformBaseUrl, workDir);
                case "tofu" -> downloadVerifyAndExtractZip(coords, tofuBaseUrl, workDir);
                case "opa" -> downloadAndVerifyOpa(coords, workDir);
                case "infracost" -> downloadVerifyAndExtractInfracost(coords, workDir);
                default -> throw new IllegalArgumentException("Unsupported tool: " + coords.tool());
            };
            String binarySha256 = sha256Hex(extractedBinary);
            if (inventory.find(coords).map(BinaryInventory.Entry::digest)
                    .filter(d -> !d.equalsIgnoreCase(binarySha256)).isPresent()) {
                throw new IOException("Trusted executable checksum mismatch");
            }
            if (redisTemplate != null && !owned(coords, leases.get(coords), "expire", "180"))
                throw new IOException("Lost download lease");
            storageTypeService.saveCachedBinary(
                    coords.tool(), coords.version(), coords.os(), coords.arch(), extractedBinary, binarySha256);
            inventory.publish(coords, binarySha256);
            clearFailure(coords.failureKey());
            log.info("Cached verified {} v{} ({}_{}) binary in storage (sha256={})",
                    coords.tool(), coords.version(), coords.os(), coords.arch(), binarySha256);
        } catch (Exception e) {
            log.warn("Failed to cache binary {} v{} ({}_{}): {}",
                    coords.tool(), coords.version(), coords.os(), coords.arch(), e.getClass().getSimpleName());
            recordFailure(coords.failureKey(), "Binary verification or download failed");
        } finally {
            if (workDir != null) {
                FileUtils.deleteQuietly(workDir.toFile());
            }
        }
    }

    private Path downloadVerifyAndExtractZip(Coordinates coords, String baseUrl, Path workDir) throws IOException {
        boolean tofu = "tofu".equals(coords.tool());
        String versionSegment = tofu ? "v" + coords.version() : coords.version();
        String archiveName = String.format("%s_%s_%s_%s.zip", coords.tool(), coords.version(), coords.os(), coords.arch());
        String checksumsName = String.format("%s_%s_SHA256SUMS", coords.tool(), coords.version());

        String archiveUrl = String.format("%s/%s/%s", baseUrl, versionSegment, archiveName);
        String checksumsUrl = String.format("%s/%s/%s", baseUrl, versionSegment, checksumsName);

        Path archiveFile = workDir.resolve(archiveName);
        Path checksumsFile = workDir.resolve(checksumsName);
        downloadToFile(archiveUrl, archiveFile, maxArchiveBytes);
        downloadToFile(checksumsUrl, checksumsFile, maxChecksumBytes);

        String expectedSha256 = extractHashForFilename(
                Files.readString(checksumsFile, StandardCharsets.UTF_8), archiveName)
                .orElseThrow(() -> new IllegalStateException("Missing SHA256 entry for " + archiveName));
        verifyFileSha256(archiveFile, expectedSha256, archiveName);

        Path extracted = workDir.resolve(coords.tool());
        extractZipEntry(archiveFile, coords.tool(), extracted, maxExtractedBytes);
        return extracted;
    }

    private Path downloadAndVerifyOpa(Coordinates coords, Path workDir) throws IOException {
        String downloadName = String.format("opa_%s_%s", coords.os(), coords.arch());
        String primaryUrl = String.format("%s/v%s/%s", opaBaseUrl, coords.version(), downloadName);
        Path binaryFile = workDir.resolve("opa");
        Path checksumFile = workDir.resolve("opa.sha256");

        try {
            downloadToFile(primaryUrl, binaryFile, maxArchiveBytes);
            downloadToFile(primaryUrl + ".sha256", checksumFile, maxChecksumBytes);
        } catch (RuntimeException e) {
            if (!DEFAULT_OPA_BASE_URL.equals(opaBaseUrl)) {
                throw e;
            }
            String fallbackUrl = String.format("%s/v%s/%s", DEFAULT_OPA_FALLBACK_BASE_URL, coords.version(), downloadName);
            log.warn("OPA primary download failed ({}), trying fallback {}", e.getMessage(), fallbackUrl);
            downloadToFile(fallbackUrl, binaryFile, maxArchiveBytes);
            downloadToFile(fallbackUrl + ".sha256", checksumFile, maxChecksumBytes);
        }

        String expectedSha256 = extractSingleSha256(Files.readString(checksumFile, StandardCharsets.UTF_8))
                .orElseThrow(() -> new IllegalStateException("Missing SHA256 digest in OPA checksum file"));
        verifyFileSha256(binaryFile, expectedSha256, downloadName);
        return binaryFile;
    }

    private Path downloadVerifyAndExtractInfracost(Coordinates coords, Path workDir) throws IOException {
        String archiveName = String.format("infracost-%s-%s.tar.gz", coords.os(), coords.arch());
        String archiveUrl = String.format("%s/v%s/%s", infracostBaseUrl, coords.version(), archiveName);
        Path archiveFile = workDir.resolve(archiveName);
        Path checksumFile = workDir.resolve(archiveName + ".sha256");

        downloadToFile(archiveUrl, archiveFile, maxArchiveBytes);
        downloadToFile(archiveUrl + ".sha256", checksumFile, maxChecksumBytes);

        String expectedSha256 = extractSingleSha256(Files.readString(checksumFile, StandardCharsets.UTF_8))
                .orElseThrow(() -> new IllegalStateException("Missing SHA256 digest in Infracost checksum file"));
        verifyFileSha256(archiveFile, expectedSha256, archiveName);

        Path extracted = workDir.resolve("infracost");
        extractInfracostExecutable(archiveFile, coords.os(), coords.arch(), extracted, maxExtractedBytes);
        return extracted;
    }

    private void downloadToFile(String url, Path target, long maxBytes) {
        AtomicLong bytesRead = new AtomicLong(0);
        Flux<DataBuffer> body = webClient.get()
                .uri(url)
                .retrieve()
                .onStatus(status -> !status.is2xxSuccessful(), resp ->
                        Mono.error(new IllegalStateException(
                                "Unexpected HTTP " + resp.statusCode().value() + " downloading " + url)))
                .bodyToFlux(DataBuffer.class)
                .handle((buffer, sink) -> {
                    long updated = bytesRead.addAndGet(buffer.readableByteCount());
                    if (updated > maxBytes) {
                        DataBufferUtils.release(buffer);
                        sink.error(new IllegalStateException(
                                "Download from " + url + " exceeds maximum allowed size of " + maxBytes + " bytes"));
                        return;
                    }
                    sink.next(buffer);
                });
        try {
            DataBufferUtils.write(body, target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
                    .block(downloadTimeout);
        } catch (RuntimeException e) {
            FileUtils.deleteQuietly(target.toFile());
            throw e;
        }
    }

    private boolean isSafeRedirect(HttpClientRequest request, HttpClientResponse response) {
        int code = response.status().code();
        if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) {
            return false;
        }
        String location = response.responseHeaders().get("Location");
        if (location == null || location.isBlank()) {
            return false;
        }
        URI sourceUri = parseUriQuietly(response.resourceUrl() != null ? response.resourceUrl() : request.resourceUrl());
        URI targetUri;
        try {
            targetUri = sourceUri != null ? sourceUri.resolve(location.trim()) : URI.create(location.trim());
        } catch (IllegalArgumentException e) {
            log.warn("Blocked malformed binary redirect location: {}", location);
            return false;
        }
        String targetScheme = targetUri.getScheme();
        if (targetScheme == null
                || (!"http".equalsIgnoreCase(targetScheme) && !"https".equalsIgnoreCase(targetScheme))) {
            log.warn("Blocked unsupported binary redirect scheme: {}", targetScheme);
            return false;
        }
        if (sourceUri != null && "https".equalsIgnoreCase(sourceUri.getScheme())
                && !"https".equalsIgnoreCase(targetScheme)) {
            log.warn("Blocked HTTPS->HTTP downgrade redirect from {} to {}", sourceUri, targetUri);
            return false;
        }
        String host = targetUri.getHost();
        if (host == null || host.isBlank()) {
            log.warn("Blocked binary redirect with empty host: {}", targetUri);
            return false;
        }
        if (!blockPrivateRedirects) {
            return true;
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (DestinationUrlValidator.isDisallowedAddress(address)) {
                    log.warn("Blocked binary redirect to disallowed internal/private address: {} ({})",
                            host, address.getHostAddress());
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            log.warn("Blocked binary redirect with unresolvable host {}: {}", host, e.getMessage());
            return false;
        }
    }

    private static URI parseUriQuietly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void extractZipEntry(
            Path archiveFile, String expectedBinaryName, Path destination, long maxExtractedBytes) throws IOException {
        try (ZipInputStream zipIn = new ZipInputStream(new BufferedInputStream(Files.newInputStream(archiveFile)))) {
            ZipEntry entry;
            int entries = 0;
            while ((entry = zipIn.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IllegalStateException("Zip archive exceeds maximum entry limit of " + MAX_ARCHIVE_ENTRIES);
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (entryName.contains("..")) {
                    throw new IllegalStateException("Unsafe zip entry path: " + entryName);
                }
                if (FilenameUtils.getName(entryName).equals(expectedBinaryName)) {
                    copyWithLimit(zipIn, destination, maxExtractedBytes);
                    return;
                }
            }
        }
        throw new IllegalStateException("Expected binary " + expectedBinaryName + " not found in zip " + archiveFile.getFileName());
    }

    private static void extractInfracostExecutable(
            Path archiveFile, String os, String arch, Path destination, long maxExtractedBytes) throws IOException {
        String altName = String.format("infracost-%s-%s", os, arch);
        try (InputStream fileIn = Files.newInputStream(archiveFile);
             BufferedInputStream bufferedIn = new BufferedInputStream(fileIn);
             GzipCompressorInputStream gzipIn = new GzipCompressorInputStream(bufferedIn);
             TarArchiveInputStream tarIn = new TarArchiveInputStream(gzipIn)) {
            TarArchiveEntry entry;
            int entries = 0;
            while ((entry = tarIn.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IllegalStateException("Tar archive exceeds maximum entry limit of " + MAX_ARCHIVE_ENTRIES);
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (entryName.contains("..")) {
                    throw new IllegalStateException("Unsafe tar entry path: " + entryName);
                }
                String baseName = FilenameUtils.getName(entryName);
                if ("infracost".equals(baseName) || altName.equals(baseName)) {
                    copyWithLimit(tarIn, destination, maxExtractedBytes);
                    return;
                }
            }
        }
        throw new IllegalStateException("Expected infracost executable not found in archive " + archiveFile.getFileName());
    }

    private static void copyWithLimit(InputStream in, Path destination, long maxBytes) throws IOException {
        long total = 0L;
        byte[] buffer = new byte[8192];
        try (OutputStream out = Files.newOutputStream(destination, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalStateException(
                            "Extracted binary exceeds maximum allowed size of " + maxBytes + " bytes");
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException | RuntimeException e) {
            FileUtils.deleteQuietly(destination.toFile());
            throw e;
        }
        if (total == 0L) {
            FileUtils.deleteQuietly(destination.toFile());
            throw new IllegalStateException("Extracted binary is empty: " + destination.getFileName());
        }
    }

    private static Optional<String> extractHashForFilename(String content, String targetFilename) {
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            if (parts.length >= 2) {
                String candidateFile = parts[parts.length - 1];
                if (candidateFile.startsWith("*")) {
                    candidateFile = candidateFile.substring(1);
                }
                if (targetFilename.equals(candidateFile)) {
                    return extractSingleSha256(parts[0]);
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> extractSingleSha256(String content) {
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = SHA256_HEX.matcher(content.trim());
        return matcher.find() ? Optional.of(matcher.group(1).toLowerCase(Locale.ROOT)) : Optional.empty();
    }

    private static void verifyFileSha256(Path file, String expectedSha256, String label) throws IOException {
        String actual = sha256Hex(file);
        if (!expectedSha256.equalsIgnoreCase(actual)) {
            throw new IllegalStateException(String.format(
                    "SHA-256 verification failed for %s: expected=%s actual=%s", label, expectedSha256, actual));
        }
    }

    static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            try (InputStream in = Files.newInputStream(file)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean isDownloadInFlight(Coordinates coords, JobKey jobKey) {
        if (inFlightDownloads.contains(coords.quartzJobName())) {
            return true;
        }
        if (redisTemplate != null) {
            try {
                if (Boolean.TRUE.equals(redisTemplate.hasKey(coords.inflightKey()))) {
                    return true;
                }
            } catch (RuntimeException e) {
                log.warn("Redis in-flight binary check failed for {}: {}", coords.inflightKey(), e.getMessage());
            }
        }
        return isDownloadJobActive(jobKey);
    }

    private final ConcurrentHashMap<Coordinates, String> leases = new ConcurrentHashMap<>();

    private boolean acquire(Coordinates c) {
        if (redisTemplate == null) return true;
        String owner = java.util.UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(c.inflightKey(), owner, Duration.ofMinutes(3)))) return false;
        leases.put(c, owner);
        return true;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30000)
    public void renewDownloads() {
        leases.forEach((c, owner) -> {
            try {
                if (!owned(c, owner, "expire", "180")) leases.remove(c, owner);
            } catch (RuntimeException e) {
                log.warn("Binary lease renewal unavailable for {}", c.key());
            }
        });
    }

    private boolean owned(Coordinates c, String owner, String action, String... args) {
        if (owner == null) return false;
        String lua = "if redis.call('get',KEYS[1])==ARGV[1] then return redis.call('" + action
                + "',KEYS[1]" + (args.length == 0 ? "" : ",ARGV[2]") + ") else return 0 end";
        return Long.valueOf(1).equals(redisTemplate.execute(
                new org.springframework.data.redis.core.script.DefaultRedisScript<>(lua, Long.class),
                java.util.List.of(c.inflightKey()), args.length == 0 ? new Object[]{owner} : new Object[]{owner,args[0]}));
    }

    private void clearInFlight(Coordinates c) {
        try {
            if (redisTemplate != null) owned(c, leases.remove(c), "del");
        } finally {
            inFlightDownloads.remove(c.quartzJobName());
        }
    }

    private boolean isDownloadJobActive(JobKey jobKey) {
        if (scheduler == null) {
            return false;
        }
        try {
            return scheduler.checkExists(jobKey);
        } catch (SchedulerException e) {
            log.warn("Failed to query Quartz job {}: {}", jobKey, e.getMessage());
            return false;
        }
    }

    private void scheduleDownloadJob(JobKey jobKey, Coordinates coords) {
        JobDetail jobDetail = JobBuilder.newJob(BinaryCacheDownloadJob.class)
                .withIdentity(jobKey)
                .usingJobData(BinaryCacheDownloadJob.DATA_TOOL, coords.tool())
                .usingJobData(BinaryCacheDownloadJob.DATA_VERSION, coords.version())
                .usingJobData(BinaryCacheDownloadJob.DATA_OS, coords.os())
                .usingJobData(BinaryCacheDownloadJob.DATA_ARCH, coords.arch())
                .build();
        Trigger trigger = TriggerBuilder.newTrigger()
                .withIdentity("trigger:" + coords.quartzJobName(), QUARTZ_GROUP)
                .startNow()
                .build();
        try {
            scheduler.scheduleJob(jobDetail, trigger);
        } catch (ObjectAlreadyExistsException e) {
            log.debug("Binary cache Quartz job {} already scheduled", jobKey);
        } catch (SchedulerException e) {
            throw new IllegalStateException("Failed to schedule binary download job " + jobKey, e);
        }
    }

    private void enforceJobMissRateLimit(int jobId, Coordinates coords) {
        if (redisTemplate != null) {
            try {
                String missKey = REDIS_MISS_PREFIX + "distinct:" + jobId;
                String lua = "if redis.call('sismember',KEYS[1],ARGV[1])==1 then return 0 end "
                        + "if redis.call('scard',KEYS[1])>=tonumber(ARGV[2]) then return tonumber(ARGV[2])+1 end "
                        + "redis.call('sadd',KEYS[1],ARGV[1]); if redis.call('scard',KEYS[1])==1 then "
                        + "redis.call('expire',KEYS[1],3600) end; return 1";
                Long count = redisTemplate.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<>(lua, Long.class),
                        java.util.List.of(missKey), coords.key(), Integer.toString(maxMissesPerJob));
                if (count != null && count > maxMissesPerJob) {
                    throw new BinaryCacheRateLimitException(
                            "Job " + jobId + " exceeded binary cache miss limit (" + maxMissesPerJob + ")");
                }
                return;
            } catch (BinaryCacheRateLimitException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Redis miss rate-limit check failed for job {}; falling back to local limiter: {}",
                        jobId, e.getMessage());
            }
        }
        Instant now = Instant.now();
        if (localMissCounters.size() > MAX_LOCAL_CACHE_ENTRIES) {
            localMissCounters.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
        }
        LocalMissCounter counter = localMissCounters.compute(jobId, (id, existing) ->
                existing == null || existing.isExpired(now)
                        ? new LocalMissCounter(now.plus(Duration.ofHours(1)))
                        : existing);
        synchronized (counter) {
            if (counter.requested.contains(coords)) return;
            if (counter.requested.size() < maxMissesPerJob) {
                counter.requested.add(coords);
                return;
            }
            throw new BinaryCacheRateLimitException(
                    "Job " + jobId + " exceeded binary cache miss limit (" + maxMissesPerJob + ")");
        }
    }

    private String getCachedFailure(String key) {
        if (redisTemplate != null) {
            try {
                return redisTemplate.opsForValue().get(key);
            } catch (RuntimeException e) {
                log.warn("Redis binary cache failure lookup failed for {}; falling back to local cache: {}",
                        key, e.getMessage());
            }
        }
        LocalFailureEntry entry = localFailureCache.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.isExpired(Instant.now())) {
            localFailureCache.remove(key, entry);
            return null;
        }
        return entry.error();
    }

    private void recordFailure(String key, String message) {
        String sanitized = message == null || message.isBlank() ? "Binary download failed" : message;
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(key, sanitized, failureTtl);
                return;
            } catch (RuntimeException e) {
                log.warn("Redis binary cache failure write failed for {}; storing in local cache: {}",
                        key, e.getMessage());
            }
        }
        Instant now = Instant.now();
        if (localFailureCache.size() > MAX_LOCAL_CACHE_ENTRIES) {
            localFailureCache.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
        }
        localFailureCache.put(key, new LocalFailureEntry(sanitized, now.plus(failureTtl)));
    }

    private void clearFailure(String key) {
        localFailureCache.remove(key);
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(key);
            } catch (RuntimeException e) {
                log.warn("Redis binary cache failure clear failed for {}: {}", key, e.getMessage());
            }
        }
    }

    private static String stripTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
