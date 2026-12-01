package io.terrakube.executor.service.opa;

import io.terrakube.executor.plugin.tfstate.TerraformState;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Upstream download staging for #4075: the binary only appears at its final path complete and executable, and
 * failures or crashed pods never leave something that could be executed.
 */
class OpaBinaryServiceStagingTest {

    private static final String VERSION = "9.9.4";
    private static final String CONTENT = "complete-opa-binary";

    private final String os = OpaBinaryService.resolveOs();
    private final String arch = OpaBinaryService.resolveArchitecture();
    private final File versionDir = new File(FileUtils.getUserDirectoryPath(), ".terrakube/bin/opa/" + VERSION);
    private final File finalBinary = new File(versionDir,
            os + "_" + arch + "/" + ("windows".equals(os) ? "opa.exe" : "opa"));

    @AfterEach
    void cleanUp() {
        FileUtils.deleteQuietly(versionDir);
    }

    /** Replaces the network call; optionally fails after writing half of the bytes. */
    private static final class FakeDownloadService extends OpaBinaryService {
        final AtomicInteger downloads = new AtomicInteger();
        final boolean failAfterHalf;

        FakeDownloadService(boolean failAfterHalf) {
            super(Mockito.mock(TerraformState.class), null);
            this.failAfterHalf = failAfterHalf;
        }

        @Override
        void downloadToFile(URL url, File destination) throws IOException {
            downloads.incrementAndGet();
            byte[] data = CONTENT.getBytes(StandardCharsets.UTF_8);
            Files.write(destination.toPath(), java.util.Arrays.copyOf(data, data.length / 2));
            if (failAfterHalf) {
                throw new IOException("connection reset");
            }
            Files.write(destination.toPath(), data);
        }
    }

    @Test
    void failedDownloadLeavesNothingAtTheFinalPathNorStagingFiles() throws IOException {
        FakeDownloadService service = new FakeDownloadService(true);

        assertThrows(IllegalStateException.class, () -> service.getOpaBinary(VERSION));

        assertFalse(finalBinary.exists(), "partial binary left at the final path after a failed download");
        assertEquals(2, service.downloads.get(), "primary and fallback URLs are both tried");
        assertNoStagingFiles();
    }

    @Test
    void orphanTempFileFromACrashedPodIsNeverReturnedOrReused() throws IOException {
        Files.createDirectories(finalBinary.toPath().getParent());
        Path orphan = finalBinary.toPath().resolveSibling(finalBinary.getName() + "." + UUID.randomUUID() + ".tmp");
        Files.writeString(orphan, "partial");
        assertTrue(orphan.toFile().setExecutable(true, true));
        FakeDownloadService service = new FakeDownloadService(false);

        File binary = service.getOpaBinary(VERSION);

        assertNotEquals(orphan, binary.toPath());
        assertEquals(CONTENT, Files.readString(binary.toPath()));
        assertEquals(1, service.downloads.get());
    }

    @Test
    void secondCallUsesTheLocalCache() {
        FakeDownloadService service = new FakeDownloadService(false);

        service.getOpaBinary(VERSION);
        service.getOpaBinary(VERSION);

        assertEquals(1, service.downloads.get());
        assertTrue(finalBinary.canExecute());
    }

    private void assertNoStagingFiles() throws IOException {
        File dir = finalBinary.getParentFile();
        if (dir.exists()) {
            try (var files = Files.list(dir.toPath())) {
                assertEquals(0, files.filter(p -> p.getFileName().toString().endsWith(".tmp")).count(),
                        "staging .tmp file left behind");
            }
        }
    }
}
