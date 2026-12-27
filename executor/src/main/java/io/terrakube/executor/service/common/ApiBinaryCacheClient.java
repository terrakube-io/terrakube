package io.terrakube.executor.service.common;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.internal.BinaryCacheStatusResponse;
import io.terrakube.executor.plugin.tfstate.BinaryCacheFileSupport;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * Read-only executor client for the API-managed Quartz binary cache. Polls
 * {@code GET /api/v1/internal/binaries/{tool}/{version}/{os}/{arch}}, downloads the verified
 * executable via presigned GET (or falls back to the authenticated API streaming endpoint),
 * and checks SHA-256 before moving the binary into place. Never uploads binaries to storage.
 */
@Slf4j
@Service
public class ApiBinaryCacheClient {

    public record DownloadedBinary(File file, String sha256Hex) {
    }

    private static final String API_TFSTATE_TYPE = "ApiTerraformStateImpl";
    private static final long MAX_POLL_INTERVAL_MILLIS = 5_000L;
    private static final long DEFAULT_MAX_DOWNLOAD_BYTES = 536_870_912L;

    private final TerrakubeClient terrakubeClient;
    private final ExecutorTokenManager tokenManager;
    private final WorkspaceSecurity workspaceSecurity;
    private final boolean bootstrapAuthEnabled;
    private final String apiBaseUrl;
    private final boolean enabled;
    private final Duration pollInterval;
    private final long maxDownloadBytes;
    private final HttpClient apiHttpClient;
    private final HttpClient presignedHttpClient;

    @Autowired
    public ApiBinaryCacheClient(
            TerrakubeClient terrakubeClient,
            @Autowired(required = false) ExecutorTokenManager tokenManager,
            @Autowired(required = false) WorkspaceSecurity workspaceSecurity,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled,
            @Value("${io.terrakube.client.url:}") String apiBaseUrl,
            @Value("${io.terrakube.executor.binary-cache.via-api:false}") boolean viaApi,
            @Value("${io.terrakube.executor.plugin.tfstate.type:}") String tfStateType) {
        this(
                terrakubeClient,
                tokenManager,
                workspaceSecurity,
                bootstrapAuthEnabled,
                apiBaseUrl,
                viaApi || API_TFSTATE_TYPE.equalsIgnoreCase(tfStateType == null ? "" : tfStateType.trim()),
                Duration.ofSeconds(1));
    }

    public ApiBinaryCacheClient(
            TerrakubeClient terrakubeClient,
            ExecutorTokenManager tokenManager,
            String apiBaseUrl,
            boolean enabled,
            Duration pollInterval) {
        this(
                terrakubeClient,
                tokenManager,
                null,
                tokenManager != null,
                apiBaseUrl,
                enabled,
                pollInterval);
    }

    ApiBinaryCacheClient(
            TerrakubeClient terrakubeClient,
            ExecutorTokenManager tokenManager,
            WorkspaceSecurity workspaceSecurity,
            boolean bootstrapAuthEnabled,
            String apiBaseUrl,
            boolean enabled,
            Duration pollInterval) {
        this(
                terrakubeClient,
                tokenManager,
                workspaceSecurity,
                bootstrapAuthEnabled,
                apiBaseUrl,
                enabled,
                pollInterval,
                DEFAULT_MAX_DOWNLOAD_BYTES);
    }

    ApiBinaryCacheClient(
            TerrakubeClient terrakubeClient,
            ExecutorTokenManager tokenManager,
            WorkspaceSecurity workspaceSecurity,
            boolean bootstrapAuthEnabled,
            String apiBaseUrl,
            boolean enabled,
            Duration pollInterval,
            long maxDownloadBytes) {
        this.terrakubeClient = terrakubeClient;
        this.tokenManager = tokenManager;
        this.workspaceSecurity = workspaceSecurity;
        this.bootstrapAuthEnabled = bootstrapAuthEnabled;
        this.apiBaseUrl = normalizeBaseUrl(apiBaseUrl);
        this.enabled = enabled;
        this.pollInterval = pollInterval != null && !pollInterval.isNegative() && !pollInterval.isZero()
                ? pollInterval
                : Duration.ofSeconds(1);
        this.maxDownloadBytes = Math.max(1L, maxDownloadBytes);
        this.apiHttpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        this.presignedHttpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Optional<DownloadedBinary> downloadVerifiedBinary(
            String tool, String version, String os, String arch, File targetFile, Instant deadline) {
        if (!enabled) {
            return Optional.empty();
        }
        Instant effectiveDeadline = deadline != null ? deadline : Instant.now().plusSeconds(180);
        String normalizedVersion = stripLeadingV(version);

        BinaryCacheStatusResponse statusResponse = pollUntilReady(tool, normalizedVersion, os, arch, effectiveDeadline);
        if (statusResponse == null) {
            return Optional.empty();
        }
        String expectedSha256 = statusResponse.getSha256();
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            throw new IllegalStateException("API binary cache returned READY without sha256 for " + tool + " " + normalizedVersion);
        }

        boolean downloaded = false;
        Path tempFile = null;
        try {
            tempFile = BinaryCacheFileSupport.prepareTempTarget(targetFile);
            boolean forceStreaming = isForceStreaming();
            String presignedUrl = !forceStreaming ? statusResponse.getDownloadUrl() : null;

            if (presignedUrl != null && !presignedUrl.isBlank()) {
                try {
                    downloadToFile(URI.create(presignedUrl), tempFile, null, effectiveDeadline);
                    downloaded = true;
                } catch (IOException e) {
                    log.warn("Presigned GET download failed for {} {}: {}. Falling back to API content stream.",
                            tool, normalizedVersion, e.getMessage());
                }
            }

            if (!downloaded) {
                String fallbackPath = statusResponse.getFallbackApiPath();
                if (fallbackPath == null || fallbackPath.isBlank() || apiBaseUrl.isBlank()) {
                    throw new IllegalStateException("No download URL or API fallback path available for " + tool + " " + normalizedVersion);
                }
                String normalizedPath = fallbackPath.startsWith("/") ? fallbackPath : "/" + fallbackPath;
                String bearer = resolveBearerToken();
                downloadToFile(URI.create(apiBaseUrl + normalizedPath), tempFile, bearer, effectiveDeadline);
            }

            String actualSha256 = sha256Hex(tempFile);
            if (!expectedSha256.trim().equalsIgnoreCase(actualSha256)) {
                throw new IllegalStateException(String.format(
                        "Cached %s v%s SHA-256 mismatch: expected=%s actual=%s",
                        tool, normalizedVersion, expectedSha256, actualSha256));
            }

            BinaryCacheFileSupport.finalizeDownloadedBinary(tempFile, targetFile, tool);
            tempFile = null;
            return Optional.of(new DownloadedBinary(targetFile, actualSha256));
        } catch (IOException e) {
            throw new IllegalStateException("Failed downloading verified " + tool + " binary from API cache", e);
        } finally {
            BinaryCacheFileSupport.deleteQuietly(tempFile);
        }
    }

    private BinaryCacheStatusResponse pollUntilReady(
            String tool, String version, String os, String arch, Instant deadline) {
        while (true) {
            BinaryCacheStatusResponse response = terrakubeClient.ensureBinary(tool, version, os, arch);
            if (response == null) {
                throw new IllegalStateException("Empty response from binary cache endpoint for " + tool + " " + version);
            }
            String status = response.getStatus();
            if ("READY".equalsIgnoreCase(status)) {
                return response;
            }
            if ("FAILED".equalsIgnoreCase(status)) {
                throw new IllegalStateException("API binary cache failed for " + tool + " " + version
                        + (response.getError() != null ? ": " + response.getError() : ""));
            }
            if (!"DOWNLOADING".equalsIgnoreCase(status)) {
                throw new IllegalStateException("Unexpected binary cache status '" + status + "' for " + tool + " " + version);
            }

            long remainingMs = Duration.between(Instant.now(), deadline).toMillis();
            if (remainingMs <= 0) {
                throw new IllegalStateException("Timed out waiting for API binary cache for " + tool + " " + version);
            }
            long sleepMs = pollInterval.toMillis();
            if (response.getRetryAfterSeconds() != null && response.getRetryAfterSeconds() > 0) {
                long suggestedMs = Math.min(response.getRetryAfterSeconds() * 1000L, MAX_POLL_INTERVAL_MILLIS);
                sleepMs = Math.max(sleepMs, suggestedMs);
            }
            sleepMs = Math.min(sleepMs, remainingMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while polling API binary cache for " + tool + " " + version, e);
            }
        }
    }

    private void downloadToFile(URI uri, Path destination, String bearerToken, Instant deadline) throws IOException {
        long remainingMs = Duration.between(Instant.now(), deadline).toMillis();
        if (remainingMs <= 0) {
            throw new IOException("Binary download deadline exceeded before starting request to " + uri);
        }
        boolean authenticated = bearerToken != null && !bearerToken.isBlank();
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(remainingMs))
                .GET();
        if (authenticated) {
            reqBuilder.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
        }
        HttpClient client = authenticated ? apiHttpClient : presignedHttpClient;
        try {
            HttpResponse<InputStream> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                try (InputStream ignored = response.body()) {
                    // Drain/close response stream before failing
                } catch (IOException ignored) {
                }
                Files.deleteIfExists(destination);
                throw new IOException("Unexpected HTTP " + response.statusCode() + " downloading " + uri);
            }
            try (InputStream body = response.body();
                 OutputStream out = Files.newOutputStream(destination, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buffer = new byte[8192];
                long total = 0L;
                int read;
                while ((read = body.read(buffer)) != -1) {
                    total += read;
                    if (total > maxDownloadBytes) {
                        throw new IOException("Binary download from " + uri
                                + " exceeds maximum allowed size of " + maxDownloadBytes + " bytes");
                    }
                    out.write(buffer, 0, read);
                }
            } catch (IOException e) {
                Files.deleteIfExists(destination);
                throw e;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Files.deleteIfExists(destination);
            throw new IOException("Interrupted while downloading " + uri, e);
        }
    }

    private static String sha256Hex(Path file) throws IOException {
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

    private static String stripLeadingV(String version) {
        if (version == null) {
            return "";
        }
        String trimmed = version.trim();
        return trimmed.startsWith("v") ? trimmed.substring(1) : trimmed;
    }

    private boolean isForceStreaming() {
        if ("true".equalsIgnoreCase(System.getenv("TERRAKUBE_STORAGE_API_STREAMING"))) {
            return true;
        }
        TerraformJob job = JobContextHolder.get();
        if (job == null) {
            return false;
        }
        if (job.isUseApiStorageStreaming()) {
            return true;
        }
        return job.getEnvironmentVariables() != null
                && "true".equalsIgnoreCase(job.getEnvironmentVariables().get("TERRAKUBE_STORAGE_API_STREAMING"));
    }

    private String resolveBearerToken() {
        if (bootstrapAuthEnabled) {
            if (tokenManager == null) throw new IllegalStateException("Bootstrap token manager required");
            return tokenManager.getActiveExecutorServiceToken();
        }
        if (workspaceSecurity != null) {
            TerraformJob job = JobContextHolder.get();
            if (job != null) {
                return workspaceSecurity.generateServiceToken(
                        15, job.getOrganizationId(), job.getJobId(), job.getStepId());
            }
            return null;
        }
        return tokenManager != null ? tokenManager.getActiveExecutorServiceToken() : null;
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
