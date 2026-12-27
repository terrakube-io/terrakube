package io.terrakube.api.plugin.binary;

import com.sun.net.httpserver.HttpServer;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BinaryCacheServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private StorageTypeService storageTypeService;
    @Mock
    private Scheduler scheduler;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private HttpServer httpServer;
    private String baseUrl;
    private ThreadPoolTaskExecutor downloadExecutor;
    private BinaryCacheService service;
    @Mock BinaryInventory inventory;

    @BeforeEach
    void setUp() throws IOException {
        lenient().when(inventory.initializationState()).thenReturn("done");
        lenient().when(inventory.initialized()).thenReturn(true);
        lenient().when(valueOps.setIfAbsent(anyString(),anyString(),any(Duration.class))).thenReturn(true);
        lenient().when(redisTemplate.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<Long>>any(),
                anyList(), any(Object[].class))).thenReturn(1L);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.start();
        baseUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort();

        downloadExecutor = newDownloadExecutor(2, 32);
        service = new BinaryCacheService(
                storageTypeService,
                scheduler,
                redisTemplate,
                WebClient.builder(),
                downloadExecutor,
                2,
                60,
                900,
                5,
                30,
                baseUrl + "/terraform",
                baseUrl + "/tofu",
                baseUrl + "/opa",
                baseUrl + "/infracost");
        service.inventory = inventory;
    }

    @AfterEach
    void tearDown() {
        if (downloadExecutor != null) {
            downloadExecutor.shutdown();
        }
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    private static ThreadPoolTaskExecutor newDownloadExecutor(int maxConcurrentDownloads, int maxQueuedDownloads) {
        ThreadPoolTaskExecutor executor =
                new BinaryCacheExecutorConfig().binaryCacheDownloadExecutor(maxConcurrentDownloads, maxQueuedDownloads);
        executor.initialize();
        return executor;
    }

    @Test
    void validatesAllowlistAndNormalizesVersion() {
        BinaryCacheService.Coordinates coords = BinaryCacheService.validateAndNormalize("tofu", "v1.8.1", "linux", "amd64");
        assertEquals("1.8.1", coords.version());

        assertThrows(IllegalArgumentException.class, () -> BinaryCacheService.validateAndNormalize("kubectl", "1.0.0", "linux", "amd64"));
        assertThrows(IllegalArgumentException.class, () -> BinaryCacheService.validateAndNormalize("terraform", "1.0.0", "windows", "amd64"));
        assertThrows(IllegalArgumentException.class, () -> BinaryCacheService.validateAndNormalize("terraform", "1.0.0", "linux", "386"));
        assertThrows(IllegalArgumentException.class, () -> BinaryCacheService.validateAndNormalize("terraform", "../../etc", "linux", "amd64"));
    }

    @Test
    void returnsReadyWithPresignedUrlOrStreamingFallback() {
        when(storageTypeService.binaryIdentity(anyString())).thenReturn(Optional.of("v1"));
        when(inventory.find(any())).thenReturn(Optional.of(new BinaryInventory.Entry("key","v1","abc123","import")));
        when(storageTypeService.generateBinaryDownloadUrl("terraform", "1.9.5", "linux", "amd64", Duration.ofSeconds(900)))
                .thenReturn(Optional.of(new PresignedUrl("https://cdn.example/tf", "GET", Map.of(), Instant.now().plusSeconds(900))));

        BinaryCacheService.BinaryCacheStatus ready = service.ensureBinary(10, "terraform", "1.9.5", "linux", "amd64", false);
        assertEquals("READY", ready.status());
        assertEquals("https://cdn.example/tf", ready.downloadUrl());
        assertEquals("abc123", ready.sha256());
        assertEquals("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64/content", ready.fallbackApiPath());

        BinaryCacheService.BinaryCacheStatus streaming = service.ensureBinary(10, "terraform", "1.9.5", "linux", "amd64", true);
        assertEquals("READY", streaming.status());
        assertNull(streaming.downloadUrl());
    }

    @Test
    void returnsCachedFailureFastAndEnforcesRateLimitAndQuartzDeduplication() throws Exception {
        // Cached failure returns FAILED immediately without touching Quartz
        when(valueOps.get("binary-cache-failed:opa:1.2.3:linux:amd64")).thenReturn("upstream 404");

        BinaryCacheService.BinaryCacheStatus failed = service.ensureBinary(10, "opa", "1.2.3", "linux", "amd64", false);
        assertEquals("FAILED", failed.status());
        assertEquals("Binary verification or download failed", failed.error());
        verifyNoInteractions(scheduler);

        // Already-running Quartz job skips miss increment and returns DOWNLOADING
        when(valueOps.get("binary-cache-failed:terraform:1.9.5:linux:amd64")).thenReturn(null);
        when(scheduler.checkExists(JobKey.jobKey("binary-cache:terraform:1.9.5:linux:amd64", "binary-cache"))).thenReturn(true);
        BinaryCacheService.BinaryCacheStatus deduped = service.ensureBinary(10, "terraform", "1.9.5", "linux", "amd64", false);
        assertEquals("DOWNLOADING", deduped.status());
        verify(valueOps, never()).increment(anyString());

        // Miss rate limit enforces 429 condition
        when(scheduler.checkExists(any(JobKey.class))).thenReturn(false);
        when(redisTemplate.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<Long>>any(),
                org.mockito.ArgumentMatchers.anyList(), anyString(), anyString())).thenReturn(1L, 3L);

        BinaryCacheService.BinaryCacheStatus scheduled = service.ensureBinary(10, "terraform", "1.9.5", "linux", "amd64", false);
        assertEquals("DOWNLOADING", scheduled.status());
        ArgumentCaptor<JobDetail> jobCaptor = ArgumentCaptor.forClass(JobDetail.class);
        verify(scheduler).scheduleJob(jobCaptor.capture(), any(Trigger.class));
        assertEquals("terraform", jobCaptor.getValue().getJobDataMap().getString(BinaryCacheDownloadJob.DATA_TOOL));

        assertThrows(BinaryCacheRateLimitException.class,
                () -> service.ensureBinary(10, "terraform", "1.9.5", "linux", "amd64", false));
    }

    @Test
    void downloadsVerifiesAndStoresTerraformZipAndInfracostTarGzAndRejectsMismatch() throws Exception {
        byte[] tfBin = "#!/bin/sh\necho terraform-bin\n".getBytes(StandardCharsets.UTF_8);
        byte[] tfZip = createZip("terraform", tfBin);
        String tfZipSha = sha256(tfZip);
        String tfBinSha = sha256(tfBin);

        httpServer.createContext("/terraform/1.9.5/terraform_1.9.5_linux_amd64.zip", ex -> {
            ex.sendResponseHeaders(200, tfZip.length);
            ex.getResponseBody().write(tfZip);
            ex.close();
        });
        httpServer.createContext("/terraform/1.9.5/terraform_1.9.5_SHA256SUMS", ex -> {
            byte[] body = (tfZipSha + "  terraform_1.9.5_linux_amd64.zip\n").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });

        doAnswer(inv -> {
            Path p = inv.getArgument(4);
            assertArrayEquals(tfBin, Files.readAllBytes(p));
            assertEquals(tfBinSha, inv.getArgument(5));
            return null;
        }).when(storageTypeService).saveCachedBinary(eq("terraform"), eq("1.9.5"), eq("linux"), eq("amd64"), any(Path.class), anyString());

        service.downloadAndCache("terraform", "1.9.5", "linux", "amd64");
        verify(storageTypeService).saveCachedBinary(eq("terraform"), eq("1.9.5"), eq("linux"), eq("amd64"), any(Path.class), eq(tfBinSha));
        verify(redisTemplate).delete("binary-cache-failed:terraform:1.9.5:linux:amd64");

        // Infracost tar.gz
        byte[] icBin = "#!/bin/sh\necho infracost-bin\n".getBytes(StandardCharsets.UTF_8);
        byte[] icTarGz = createTarGz("infracost-linux-arm64", icBin);
        String icTarSha = sha256(icTarGz);
        String icBinSha = sha256(icBin);
        httpServer.createContext("/infracost/v0.10.50/infracost-linux-arm64.tar.gz", ex -> {
            ex.sendResponseHeaders(200, icTarGz.length);
            ex.getResponseBody().write(icTarGz);
            ex.close();
        });
        httpServer.createContext("/infracost/v0.10.50/infracost-linux-arm64.tar.gz.sha256", ex -> {
            byte[] body = (icTarSha + "  infracost-linux-arm64.tar.gz\n").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });

        service.downloadAndCache("infracost", "0.10.50", "linux", "arm64");
        verify(storageTypeService).saveCachedBinary(eq("infracost"), eq("0.10.50"), eq("linux"), eq("arm64"), any(Path.class), eq(icBinSha));

        // Corrupted checksum for OPA records failure and never saves to storage
        byte[] opaBin = "opa-bytes".getBytes(StandardCharsets.UTF_8);
        httpServer.createContext("/opa/v1.0.0/opa_linux_amd64", ex -> {
            ex.sendResponseHeaders(200, opaBin.length);
            ex.getResponseBody().write(opaBin);
            ex.close();
        });
        httpServer.createContext("/opa/v1.0.0/opa_linux_amd64.sha256", ex -> {
            byte[] body = ("0".repeat(64) + "  opa_linux_amd64\n").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });

        service.downloadAndCache("opa", "1.0.0", "linux", "amd64");
        verify(storageTypeService, never()).saveCachedBinary(eq("opa"), anyString(), anyString(), anyString(), any(), anyString());
        verify(valueOps).set(eq("binary-cache-failed:opa:1.0.0:linux:amd64"), contains("Binary verification or download failed"), eq(Duration.ofSeconds(60)));
    }

    @Test
    void enforcesByteCapsZipBombLimitPrivateRedirectBlockInMemoryFallbackAndConfigurableOs() throws Exception {
        // 1. In-memory fallback (redisTemplate == null) enforces miss limit and negative cache
        ThreadPoolTaskExecutor noRedisExecutor = newDownloadExecutor(1, 4);
        BinaryCacheService noRedisService = new BinaryCacheService(
                storageTypeService,
                scheduler,
                null,
                WebClient.builder(),
                noRedisExecutor,
                1,
                60,
                900,
                5,
                30,
                "linux,darwin",
                true,
                512,
                256,
                64,
                baseUrl + "/terraform",
                baseUrl + "/tofu",
                baseUrl + "/opa",
                baseUrl + "/infracost");
        noRedisService.inventory = inventory;
        try {
            BinaryCacheService.Coordinates darwinCoords = noRedisService.validateAndNormalizeCoordinates("opa", "1.0.0", "darwin", "arm64");
            assertEquals("darwin", darwinCoords.os());

            BinaryCacheService.BinaryCacheStatus queued = noRedisService.ensureBinary(77, "opa", "1.0.0", "darwin", "arm64", false);
            assertEquals("DOWNLOADING", queued.status());
            for (int i=0; i<6; i++) assertEquals("DOWNLOADING",
                    noRedisService.ensureBinary(77, "opa", "1.0.0", "darwin", "arm64", false).status());
            assertThrows(BinaryCacheRateLimitException.class,
                    () -> noRedisService.ensureBinary(77, "tofu", "1.8.0", "linux", "amd64", false));

            // 2. Oversized archive (> 512 bytes) rejected by streaming cap before saving
            byte[] oversized = new byte[600];
            httpServer.createContext("/opa/v2.0.0/opa_linux_amd64", ex -> {
                ex.sendResponseHeaders(200, oversized.length);
                ex.getResponseBody().write(oversized);
                ex.close();
            });
            noRedisService.downloadAndCache("opa", "2.0.0", "linux", "amd64");
            BinaryCacheService.BinaryCacheStatus cachedFail = noRedisService.ensureBinary(78, "opa", "2.0.0", "linux", "amd64", false);
            assertEquals("FAILED", cachedFail.status());
            assertTrue(cachedFail.error().contains("Binary verification or download failed"));

            // 3. Zip bomb (> maxExtractedBytes = 64 bytes) rejected cleanly
            byte[] zipBombContent = "A".repeat(120).getBytes(StandardCharsets.UTF_8);
            byte[] zipBomb = createZip("terraform", zipBombContent);
            String zipBombSha = sha256(zipBomb);
            httpServer.createContext("/terraform/2.0.1/terraform_2.0.1_linux_amd64.zip", ex -> {
                ex.sendResponseHeaders(200, zipBomb.length);
                ex.getResponseBody().write(zipBomb);
                ex.close();
            });
            httpServer.createContext("/terraform/2.0.1/terraform_2.0.1_SHA256SUMS", ex -> {
                byte[] body = (zipBombSha + "  terraform_2.0.1_linux_amd64.zip\n").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            noRedisService.downloadAndCache("terraform", "2.0.1", "linux", "amd64");
            BinaryCacheService.BinaryCacheStatus bombFail = noRedisService.ensureBinary(79, "terraform", "2.0.1", "linux", "amd64", false);
            assertEquals("FAILED", bombFail.status());
            assertTrue(bombFail.error().contains("Binary verification or download failed"));

            // 4. Private IP redirect blocked when blockPrivateRedirects=true
            httpServer.createContext("/opa/v2.0.2/opa_linux_amd64", ex -> {
                ex.getResponseHeaders().add("Location", baseUrl + "/private-target");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            noRedisService.downloadAndCache("opa", "2.0.2", "linux", "amd64");
            BinaryCacheService.BinaryCacheStatus redirectFail = noRedisService.ensureBinary(80, "opa", "2.0.2", "linux", "amd64", false);
            assertEquals("FAILED", redirectFail.status());
            assertTrue(redirectFail.error().contains("Binary verification or download failed"));

            // 5. submitDownloadAsync runs off caller thread and tracks in-flight status
            CountDownLatch downloadStarted = new CountDownLatch(1);
            CountDownLatch releaseDownload = new CountDownLatch(1);
            httpServer.createContext("/opa/v2.0.3/opa_linux_amd64", ex -> {
                downloadStarted.countDown();
                try {
                    releaseDownload.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                ex.sendResponseHeaders(404, -1);
                ex.close();
            });
            noRedisService.submitDownloadAsync("opa", "2.0.3", "linux", "amd64");
            assertTrue(downloadStarted.await(5, TimeUnit.SECONDS));
            BinaryCacheService.BinaryCacheStatus inFlight = noRedisService.ensureBinary(77, "opa", "2.0.3", "linux", "amd64", false);
            assertEquals("DOWNLOADING", inFlight.status());
            releaseDownload.countDown();
        } finally {
            noRedisExecutor.shutdown();
        }
    }

    private static byte[] createZip(String entryName, byte[] content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(baos)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(content);
            zip.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] createTarGz(String entryName, byte[] content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(baos);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            TarArchiveEntry entry = new TarArchiveEntry(entryName);
            entry.setSize(content.length);
            tar.putArchiveEntry(entry);
            tar.write(content);
            tar.closeArchiveEntry();
        }
        return baos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test void waitForOneInventoryRetryThenReportFailureUntilRecovery() {
        when(inventory.initializationState()).thenReturn("new", "retry", "failed", "done");
        for (String status : java.util.List.of("DOWNLOADING", "DOWNLOADING", "FAILED")) {
            assertEquals(status, service.ensureBinary(1, "terraform", "1.9.5", "linux", "amd64", true).status());
        }
        verifyNoInteractions(scheduler);
        when(storageTypeService.binaryIdentity(anyString())).thenReturn(Optional.of("v1"));
        when(inventory.find(any())).thenReturn(Optional.of(new BinaryInventory.Entry("key","v1","abc","import")));
        assertEquals("READY", service.ensureBinary(1, "terraform", "1.9.5", "linux", "amd64", true).status());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void missingBinaryQueuesRepairBeforeReady(boolean streaming) throws Exception {
        var entry = new BinaryInventory.Entry("terraform/1.9.5/linux_amd64/terraform", "v1", "abc", "import");
        when(inventory.find(any())).thenReturn(Optional.of(entry));
        when(storageTypeService.binaryIdentity(entry.key())).thenReturn(Optional.empty(), Optional.of("v2"));
        assertEquals("DOWNLOADING", service.ensureBinary(1, "terraform", "1.9.5", "linux", "amd64", streaming).status());
        verify(inventory).markForRepair(entry);
        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
        assertEquals("READY", service.ensureBinary(1, "terraform", "1.9.5", "linux", "amd64", streaming).status());
    }

    @Test void unavailableStorageDoesNotInvalidateInventory() {
        when(inventory.find(any())).thenReturn(Optional.of(new BinaryInventory.Entry("key","v1","abc","import")));
        when(storageTypeService.binaryIdentity(anyString())).thenThrow(new IllegalStateException());
        assertEquals("FAILED", service.ensureBinary(1, "terraform", "1.9.5", "linux", "amd64", true).status());
        verify(inventory, never()).markForRepair(any());
        verifyNoInteractions(scheduler);
    }
}
