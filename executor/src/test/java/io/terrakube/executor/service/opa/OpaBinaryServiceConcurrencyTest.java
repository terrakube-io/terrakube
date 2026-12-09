package io.terrakube.executor.service.opa;

import io.terrakube.executor.plugin.tfstate.TerraformState;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression test for #4075: concurrent policy evaluations on a cold executor must stage the OPA binary
 * only once and never hand out a partially written file.
 */
class OpaBinaryServiceConcurrencyTest {

    private static final String VERSION = "9.9.5";
    private static final String FULL_CONTENT = "opa-binary-complete-content";
    private static final int THREADS = 8;

    private TerraformState terraformState;
    private OpaBinaryService opaBinaryService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        terraformState = Mockito.mock(TerraformState.class);
        RedisTemplate<String, Object> redisTemplate = Mockito.mock(RedisTemplate.class);
        ValueOperations<String, Object> valueOperations = Mockito.mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        opaBinaryService = new OpaBinaryService(terraformState, redisTemplate);
        deleteCache();
    }

    @AfterEach
    void tearDown() {
        deleteCache();
    }

    private static void deleteCache() {
        FileUtils.deleteQuietly(new File(FileUtils.getUserDirectoryPath(), ".terrakube/bin/opa/" + VERSION));
    }

    @Test
    void concurrentCallsOnColdCacheRestoreBinaryOnceAndNeverReturnPartialFile() throws Exception {
        AtomicInteger restores = new AtomicInteger();
        // Simulates a slow, non-atomic write into the file handed to the state backend.
        when(terraformState.downloadOpaBinary(eq(VERSION), anyString(), anyString(), any(File.class)))
                .thenAnswer(invocation -> {
                    restores.incrementAndGet();
                    File target = invocation.getArgument(3);
                    FileUtils.writeStringToFile(target, "opa-", StandardCharsets.UTF_8);
                    Thread.sleep(200);
                    FileUtils.writeStringToFile(target, FULL_CONTENT, StandardCharsets.UTF_8);
                    return true;
                });

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int i = 0; i < THREADS; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    File binary = opaBinaryService.getOpaBinary(VERSION);
                    assertTrue(binary.canExecute(), "binary returned before it was executable");
                    // What the caller would execve() right now must be the complete file.
                    return FileUtils.readFileToString(binary, StandardCharsets.UTF_8);
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                assertEquals(FULL_CONTENT, result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, restores.get(), "OPA binary should be restored once per version on a cold cache");
        verify(terraformState, never()).saveOpaBinary(anyString(), anyString(), anyString(), any(File.class));
    }

    @Test
    void concurrentCallsOnColdCacheDownloadUpstreamOnceAndNeverExposePartialFile() throws Exception {
        when(terraformState.downloadOpaBinary(anyString(), anyString(), anyString(), any(File.class))).thenReturn(false);
        AtomicInteger downloads = new AtomicInteger();
        AtomicInteger partialSeen = new AtomicInteger();
        File[] finalPath = new File[1];
        OpaBinaryService service = new OpaBinaryService(terraformState, null) {
            @Override
            void downloadToFile(java.net.URL url, File destination) throws java.io.IOException {
                downloads.incrementAndGet();
                assertNotEquals(finalPath[0], destination, "upstream download must not write to the final path");
                FileUtils.writeStringToFile(destination, "opa-", StandardCharsets.UTF_8);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (finalPath[0].exists()) {
                    partialSeen.incrementAndGet();
                }
                FileUtils.writeStringToFile(destination, FULL_CONTENT, StandardCharsets.UTF_8);
            }
        };
        String os = OpaBinaryService.resolveOs();
        String arch = OpaBinaryService.resolveArchitecture();
        finalPath[0] = new File(FileUtils.getUserDirectoryPath(), String.format(".terrakube/bin/opa/%s/%s_%s/%s",
                VERSION, os, arch, "windows".equals(os) ? "opa.exe" : "opa"));

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int i = 0; i < THREADS; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    File binary = service.getOpaBinary(VERSION);
                    assertTrue(binary.canExecute(), "binary returned before it was executable");
                    return FileUtils.readFileToString(binary, StandardCharsets.UTF_8);
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                assertEquals(FULL_CONTENT, result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, downloads.get(), "OPA binary should be downloaded once per version on a cold cache");
        assertEquals(0, partialSeen.get(), "final path existed while the download was still in progress");
        File[] leftovers = finalPath[0].getParentFile().listFiles((dir, name) -> name.endsWith(".tmp"));
        assertEquals(0, leftovers == null ? 0 : leftovers.length, "temp staging files left behind");
        verify(terraformState, times(1)).saveOpaBinary(eq(VERSION), eq(os), eq(arch), eq(finalPath[0]));
    }
}
