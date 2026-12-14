package io.terrakube.api.plugin.storage.local;

import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * What an executor without storage access sends through the API lands where the local storage reads it, and
 * where the executor's own local storage writes it.
 */
class LocalStorageTypeServiceImplExecutorUploadsTest {

    private static final String ORG = "org1";
    private static final String WS = "ws1";
    private static final String JOB = "42";
    private static final String STEP = "step1";
    private static final byte[] DATA = "data".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path home;

    @TempDir
    Path shared;

    private MockedStatic<FileUtils> fileUtils;

    private final LocalStorageTypeServiceImpl storage = new LocalStorageTypeServiceImpl(
            new StorageRetryMetrics(new SimpleMeterRegistry()));

    @BeforeEach
    void useTemporaryHome() {
        fileUtils = mockStatic(FileUtils.class, CALLS_REAL_METHODS);
        fileUtils.when(FileUtils::getUserDirectoryPath).thenReturn(home.toString());
    }

    @AfterEach
    void restoreHome() {
        fileUtils.close();
        System.clearProperty("terrakube.local.shared.directory");
    }

    private Path local(String relative) {
        return home.resolve(".terraform-spring-boot/local").resolve(relative);
    }

    @Test
    void stepOutputAndItsPartsGoWhereTheyAreRead() throws IOException {
        storage.uploadStepOutput(ORG, JOB, STEP, DATA);
        storage.uploadStepOutputPart(ORG, JOB, STEP, 1, "a".getBytes());
        storage.uploadStepOutputPart(ORG, JOB, STEP, 12, "bc".getBytes());

        assertArrayEquals(DATA, Files.readAllBytes(local("output/org1/42/step1.tfoutput")));
        assertArrayEquals(DATA, storage.getStepOutput(ORG, JOB, STEP));
        assertTrue(Files.isRegularFile(local("output/org1/42/step1.parts/000012.part")));
        assertEquals(List.of(new StepOutputPart("000001.part", 1), new StepOutputPart("000012.part", 2)),
                storage.listStepOutputParts(ORG, JOB, STEP).stream()
                        .sorted((a, b) -> a.name().compareTo(b.name())).toList());

        storage.deleteStepOutputParts(ORG, JOB, STEP);
        assertTrue(storage.listStepOutputParts(ORG, JOB, STEP).isEmpty());
        assertFalse(Files.exists(local("output/org1/42/step1.parts")));
        assertTrue(Files.exists(local("output/org1/42/step1.tfoutput")));
        // Nothing to delete is not an error.
        storage.deleteStepOutputParts(ORG, JOB, STEP);
    }

    @Test
    void planAndPlanJsonSitSideBySide() throws IOException {
        storage.uploadTerraformPlan(ORG, WS, JOB, STEP, DATA);
        storage.uploadTerraformPlanJson(ORG, WS, JOB, STEP, "{}".getBytes());

        assertArrayEquals(DATA, Files.readAllBytes(local("state/org1/ws1/42/step1/terraformLibrary.tfPlan")));
        assertArrayEquals("{}".getBytes(), Files.readAllBytes(local("state/org1/ws1/42/step1/terraformLibrary.tfPlan.json")));
        assertArrayEquals(DATA, storage.getTerraformPlan(ORG, WS, JOB, STEP));
        assertArrayEquals("{}".getBytes(), storage.getTerraformPlanJson(ORG, WS, JOB, STEP));
        assertEquals(0, storage.getTerraformPlanJson(ORG, WS, JOB, "other").length);
    }

    @Test
    void historyRawLeavesTheCurrentStateAlone() throws IOException {
        byte[] current = "current".getBytes();
        storage.saveCurrentTerraformState(ORG, WS, current);

        storage.uploadStateHistoryRaw(ORG, WS, "h1", DATA);

        assertArrayEquals(DATA, Files.readAllBytes(local("state/org1/ws1/state/h1.raw.json")));
        assertArrayEquals(DATA, storage.getTerraformStateJson(ORG, WS, "h1.raw"));
        assertArrayEquals(current, storage.getCurrentTerraformState(ORG, WS));
        assertFalse(Files.exists(local("state/org1/ws1/state/h1.json")));
    }

    @Test
    void historyRawWithNoCurrentStateCreatesNone() {
        storage.uploadStateHistoryRaw(ORG, WS, "h1", DATA);

        assertEquals(0, storage.getCurrentTerraformState(ORG, WS).length);
    }

    @Test
    void planArtifactsUseTheExecutorsKeyAndAreRemovedWithTheJob() throws IOException {
        storage.uploadPlanArtifacts(ORG, WS, JOB, STEP, DATA);

        assertArrayEquals(DATA, Files.readAllBytes(local("plan-artifacts/org1/ws1/42/step1/plan-artifacts.tar.gz")));
        assertArrayEquals(DATA, storage.getPlanArtifacts(ORG, WS, JOB, STEP));

        storage.deleteJobArtifacts(ORG, WS, 42);
        assertEquals(0, storage.getPlanArtifacts(ORG, WS, JOB, STEP).length);
    }

    @Test
    void theSpoolGoesWhereRecoveryReadsIt() {
        storage.saveSpooledContextPatch(ORG, JOB, STEP, "plan", DATA);

        assertTrue(Files.isRegularFile(local("context-spool/org1/42/step1-plan.json.gz")));
        assertTrue(storage.hasSpooledContextPatch(ORG, JOB, STEP, "plan"));
        assertArrayEquals(DATA, storage.getSpooledContextPatch(ORG, JOB, STEP, "plan"));
    }

    @Test
    void theSpoolFollowsTheSharedDirectory() {
        System.setProperty("terrakube.local.shared.directory", shared.toString());

        storage.saveSpooledContextPatch(ORG, JOB, STEP, "apply", DATA);

        assertTrue(Files.isRegularFile(shared.resolve(".terraform-spring-boot/local/context-spool/org1/42/step1-apply.json.gz")));
        assertArrayEquals(DATA, storage.getSpooledContextPatch(ORG, JOB, STEP, "apply"));
    }
}
