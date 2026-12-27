package io.terrakube.executor.service.common;

import com.sun.net.httpserver.HttpServer;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.internal.BinaryCacheStatusResponse;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApiBinaryCacheClientTest {

    @TempDir
    Path tempDir;

    private HttpServer httpServer;
    private String baseUrl;
    private TerrakubeClient terrakubeClient;
    private ExecutorTokenManager tokenManager;
    private ApiBinaryCacheClient client;

    @BeforeEach
    void setUp() throws IOException {
        terrakubeClient = Mockito.mock(TerrakubeClient.class);
        tokenManager = Mockito.mock(ExecutorTokenManager.class);
        when(tokenManager.getActiveExecutorServiceToken()).thenReturn("svc-jwt-token");

        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.start();
        baseUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort();

        client = new ApiBinaryCacheClient(
                terrakubeClient, tokenManager, baseUrl, true, Duration.ofMillis(20));
    }

    @AfterEach
    void tearDown() {
        JobContextHolder.clear();
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    void pollsDownloadingThenReadyAndVerifiesPresignedDownload() throws Exception {
        byte[] binBytes = "#!/bin/sh\necho ok\n".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(binBytes);
        AtomicReference<String> authHeader = new AtomicReference<>();

        httpServer.createContext("/presigned/tf", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(200, binBytes.length);
            ex.getResponseBody().write(binBytes);
            ex.close();
        });

        BinaryCacheStatusResponse downloading = new BinaryCacheStatusResponse();
        downloading.setStatus("DOWNLOADING");
        downloading.setRetryAfterSeconds(0);
        BinaryCacheStatusResponse ready = new BinaryCacheStatusResponse();
        ready.setStatus("READY");
        ready.setDownloadUrl(baseUrl + "/presigned/tf");
        ready.setSha256(sha);
        ready.setFallbackApiPath("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64/content");

        when(terrakubeClient.ensureBinary("terraform", "1.9.5", "linux", "amd64"))
                .thenReturn(downloading, ready);

        File target = tempDir.resolve("terraform/1.9.5/terraform").toFile();
        ApiBinaryCacheClient.DownloadedBinary downloaded = client.downloadVerifiedBinary(
                        "terraform", "v1.9.5", "linux", "amd64", target, Instant.now().plusSeconds(10))
                .orElseThrow();

        assertEquals(target, downloaded.file());
        assertEquals(sha, downloaded.sha256Hex());
        assertTrue(target.canExecute());
        assertArrayEquals(binBytes, Files.readAllBytes(target.toPath()));
        assertNull(authHeader.get(), "presigned request must not send Terrakube bearer token");
        verify(terrakubeClient, times(2)).ensureBinary("terraform", "1.9.5", "linux", "amd64");
    }

    @Test
    void fallsBackToApiContentStreamWithBearerTokenWhenPresignedAbsentOrFails() throws Exception {
        byte[] opaBytes = "opa-binary-content".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(opaBytes);
        AtomicReference<String> authHeader = new AtomicReference<>();

        httpServer.createContext("/api/v1/internal/binaries/opa/1.0.0/linux/amd64/content", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(200, opaBytes.length);
            ex.getResponseBody().write(opaBytes);
            ex.close();
        });
        httpServer.createContext("/unreachable", ex -> {
            ex.sendResponseHeaders(502, 0);
            ex.close();
        });

        BinaryCacheStatusResponse ready = new BinaryCacheStatusResponse();
        ready.setStatus("READY");
        ready.setDownloadUrl(baseUrl + "/unreachable");
        ready.setSha256(sha);
        ready.setFallbackApiPath("/api/v1/internal/binaries/opa/1.0.0/linux/amd64/content");
        when(terrakubeClient.ensureBinary("opa", "1.0.0", "linux", "amd64")).thenReturn(ready);

        File target = tempDir.resolve("opa/opa").toFile();
        client.downloadVerifiedBinary("opa", "1.0.0", "linux", "amd64", target, Instant.now().plusSeconds(10));

        assertEquals("Bearer svc-jwt-token", authHeader.get());
        assertArrayEquals(opaBytes, Files.readAllBytes(target.toPath()));
    }

    @Test
    void rejectsSha256MismatchAndHandlesFailedStatus() {
        byte[] tamperedBytes = "tampered".getBytes(StandardCharsets.UTF_8);
        httpServer.createContext("/tampered", ex -> {
            ex.sendResponseHeaders(200, tamperedBytes.length);
            ex.getResponseBody().write(tamperedBytes);
            ex.close();
        });

        BinaryCacheStatusResponse readyMismatch = new BinaryCacheStatusResponse();
        readyMismatch.setStatus("READY");
        readyMismatch.setDownloadUrl(baseUrl + "/tampered");
        readyMismatch.setSha256("f".repeat(64));
        when(terrakubeClient.ensureBinary("tofu", "1.8.0", "linux", "amd64")).thenReturn(readyMismatch);

        File target = tempDir.resolve("tofu/tofu").toFile();
        IllegalStateException mismatchEx = assertThrows(IllegalStateException.class, () ->
                client.downloadVerifiedBinary("tofu", "1.8.0", "linux", "amd64", target, Instant.now().plusSeconds(10)));
        assertTrue(mismatchEx.getMessage().contains("SHA-256 mismatch"));
        assertFalse(target.exists());

        BinaryCacheStatusResponse failed = new BinaryCacheStatusResponse();
        failed.setStatus("FAILED");
        failed.setError("upstream 404");
        when(terrakubeClient.ensureBinary("infracost", "0.10.50", "linux", "amd64")).thenReturn(failed);

        IllegalStateException failedEx = assertThrows(IllegalStateException.class, () ->
                client.downloadVerifiedBinary("infracost", "0.10.50", "linux", "amd64", target, Instant.now().plusSeconds(10)));
        assertTrue(failedEx.getMessage().contains("upstream 404"));
    }

    @Test
    void fallsBackToWorkspaceSecurityWhenBootstrapAuthDisabledAndHonorsJobContextStreaming() throws Exception {
        byte[] binBytes = "streamed-binary".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(binBytes);
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<Boolean> presignedCalled = new AtomicReference<>(false);

        httpServer.createContext("/presigned/should-not-call", ex -> {
            presignedCalled.set(true);
            ex.sendResponseHeaders(200, binBytes.length);
            ex.getResponseBody().write(binBytes);
            ex.close();
        });
        httpServer.createContext("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64/content", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(200, binBytes.length);
            ex.getResponseBody().write(binBytes);
            ex.close();
        });

        WorkspaceSecurity workspaceSecurity = Mockito.mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateServiceToken(15, "org-1", "job-1", "step-1"))
                .thenReturn("ws-jwt-token");

        ApiBinaryCacheClient nonBootstrapClient = new ApiBinaryCacheClient(
                terrakubeClient, tokenManager, workspaceSecurity, false, baseUrl, true, Duration.ofMillis(20));

        BinaryCacheStatusResponse ready = new BinaryCacheStatusResponse();
        ready.setStatus("READY");
        ready.setDownloadUrl(baseUrl + "/presigned/should-not-call");
        ready.setSha256(sha);
        ready.setFallbackApiPath("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64/content");
        when(terrakubeClient.ensureBinary("terraform", "1.9.5", "linux", "amd64")).thenReturn(ready);

        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setJobId("job-1");
        job.setStepId("step-1");
        job.setUseApiStorageStreaming(true);
        JobContextHolder.set(job);

        File target1 = tempDir.resolve("tf-flag/terraform").toFile();
        nonBootstrapClient.downloadVerifiedBinary("terraform", "1.9.5", "linux", "amd64", target1, Instant.now().plusSeconds(10));

        assertFalse(presignedCalled.get(), "useApiStorageStreaming=true must bypass presigned URL");
        assertEquals("Bearer ws-jwt-token", authHeader.get());
        verify(tokenManager, never()).getActiveExecutorServiceToken();

        // Also verify environmentVariables TERRAKUBE_STORAGE_API_STREAMING=true
        authHeader.set(null);
        job.setUseApiStorageStreaming(false);
        HashMap<String, String> env = new HashMap<>();
        env.put("TERRAKUBE_STORAGE_API_STREAMING", "true");
        job.setEnvironmentVariables(env);

        File target2 = tempDir.resolve("tf-env/terraform").toFile();
        nonBootstrapClient.downloadVerifiedBinary("terraform", "1.9.5", "linux", "amd64", target2, Instant.now().plusSeconds(10));

        assertFalse(presignedCalled.get(), "JobContextHolder TERRAKUBE_STORAGE_API_STREAMING=true must bypass presigned URL");
        assertEquals("Bearer ws-jwt-token", authHeader.get());
    }

    @Test
    void doesNotFollowRedirectsOnAuthenticatedContentAndEnforcesByteCap() throws Exception {
        AtomicReference<String> leakedAuth = new AtomicReference<>();
        httpServer.createContext("/redirect-target", ex -> {
            leakedAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] data = "secret-target".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
        });
        httpServer.createContext("/api/v1/internal/binaries/opa/1.0.1/linux/amd64/content", ex -> {
            ex.getResponseHeaders().add("Location", baseUrl + "/redirect-target");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        BinaryCacheStatusResponse readyRedirect = new BinaryCacheStatusResponse();
        readyRedirect.setStatus("READY");
        readyRedirect.setSha256(sha256("x".getBytes(StandardCharsets.UTF_8)));
        readyRedirect.setFallbackApiPath("/api/v1/internal/binaries/opa/1.0.1/linux/amd64/content");
        when(terrakubeClient.ensureBinary("opa", "1.0.1", "linux", "amd64")).thenReturn(readyRedirect);

        File target1 = tempDir.resolve("redirect/opa").toFile();
        assertThrows(Exception.class, () ->
                client.downloadVerifiedBinary("opa", "1.0.1", "linux", "amd64", target1, Instant.now().plusSeconds(10)));
        assertNull(leakedAuth.get(), "Authenticated /content request must not follow 302 redirects");

        // Enforces streaming byte cap
        byte[] oversized = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        httpServer.createContext("/presigned/oversized", ex -> {
            ex.sendResponseHeaders(200, oversized.length);
            ex.getResponseBody().write(oversized);
            ex.close();
        });
        ApiBinaryCacheClient cappedClient = new ApiBinaryCacheClient(
                terrakubeClient, tokenManager, null, true, baseUrl, true, Duration.ofMillis(20), 8L);
        BinaryCacheStatusResponse readyOversized = new BinaryCacheStatusResponse();
        readyOversized.setStatus("READY");
        readyOversized.setDownloadUrl(baseUrl + "/presigned/oversized");
        readyOversized.setSha256(sha256(oversized));
        when(terrakubeClient.ensureBinary("opa", "1.0.2", "linux", "amd64")).thenReturn(readyOversized);

        File target2 = tempDir.resolve("capped/opa").toFile();
        assertThrows(Exception.class, () ->
                cappedClient.downloadVerifiedBinary("opa", "1.0.2", "linux", "amd64", target2, Instant.now().plusSeconds(10)));
        assertFalse(target2.exists());
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
