package io.terrakube.api;

import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Step output and output parts an executor without storage access sends through the API. */
class ExecutorOutputControllerTest extends ExecutorStorageTestSupport {

    private static final byte[] OUTPUT = "terraform plan output\n".getBytes(StandardCharsets.UTF_8);

    private String outputPath() {
        return outputPath(ORG_ID, String.valueOf(jobId), stepId);
    }

    private static String outputPath(String org, String job, String step) {
        return "/tfoutput/v1/organization/" + org + "/job/" + job + "/step/" + step;
    }

    private String partPath(String part) {
        return outputPath() + "/parts/" + part;
    }

    @Test
    void theExecutorStoresTheOutputWhereTheApiReadsIt() {
        put(executorToken(), outputPath(), OUTPUT).statusCode(HttpStatus.CREATED.value()).body(equalTo(""));

        assertArrayEquals(OUTPUT, storageTypeService.getStepOutput(ORG_ID, String.valueOf(jobId), stepId));
    }

    @Test
    void partsAreListedWhereTheReaderFindsThemAndDeletedTogether() {
        put(executorToken(), partPath("1"), "a".getBytes()).statusCode(HttpStatus.CREATED.value());
        put(executorToken(), partPath("2"), "bb".getBytes()).statusCode(HttpStatus.CREATED.value());

        List<StepOutputPart> parts = storageTypeService.listStepOutputParts(ORG_ID, String.valueOf(jobId), stepId);
        assertEquals(List.of("000001.part", "000002.part"), parts.stream().map(StepOutputPart::name).sorted().toList());

        delete(executorToken(), outputPath() + "/parts").statusCode(HttpStatus.NO_CONTENT.value());
        assertTrue(storageTypeService.listStepOutputParts(ORG_ID, String.valueOf(jobId), stepId).isEmpty());
        // Nothing left to delete is still a success.
        delete(executorToken(), outputPath() + "/parts").statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void withoutATokenTheRequestIsUnauthorized() {
        put(null, outputPath(), OUTPUT).statusCode(HttpStatus.UNAUTHORIZED.value());
        put(null, partPath("1"), OUTPUT).statusCode(HttpStatus.UNAUTHORIZED.value());
        delete(null, outputPath() + "/parts").statusCode(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    void aRunnerTokenOrAPatIsRefused() {
        for (String token : List.of(runnerToken(), pat())) {
            put(token, outputPath(), OUTPUT).statusCode(HttpStatus.FORBIDDEN.value());
            put(token, partPath("1"), OUTPUT).statusCode(HttpStatus.FORBIDDEN.value());
            delete(token, outputPath() + "/parts").statusCode(HttpStatus.FORBIDDEN.value());
        }
        assertEquals(0, storageTypeService.getStepOutput(ORG_ID, String.valueOf(jobId), stepId).length);
    }

    @Test
    void theTokenOfAnotherStepOrJobIsRefused() {
        String otherStep = newStep(jobId).getId().toString();
        put(generateExecutorToken(jobId, otherStep), outputPath(), OUTPUT).statusCode(HttpStatus.FORBIDDEN.value());

        int otherJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        put(generateExecutorToken(otherJob, stepId), outputPath(), OUTPUT).statusCode(HttpStatus.FORBIDDEN.value());
        put(generateExecutorToken(), outputPath(), OUTPUT).statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void aPathThatDoesNotHoldTogetherIsNotFound() {
        put(executorToken(), outputPath(UUID.randomUUID().toString(), String.valueOf(jobId), stepId), OUTPUT)
                .statusCode(HttpStatus.NOT_FOUND.value());
        put(executorToken(), outputPath(ORG_ID, String.valueOf(jobId), UUID.randomUUID().toString()), OUTPUT)
                .statusCode(HttpStatus.NOT_FOUND.value());
        // A step of another job, with a token that names this job and that step.
        int otherJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        String foreignStep = newStep(otherJob).getId().toString();
        put(generateExecutorToken(jobId, foreignStep), outputPath(ORG_ID, String.valueOf(jobId), foreignStep), OUTPUT)
                .statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void malformedSegmentsAreBadRequests() {
        put(executorToken(), outputPath("not-a-uuid", String.valueOf(jobId), stepId), OUTPUT)
                .statusCode(HttpStatus.BAD_REQUEST.value());
        put(executorToken(), outputPath(ORG_ID, "abc", stepId), OUTPUT).statusCode(HttpStatus.BAD_REQUEST.value());
        put(executorToken(), outputPath(ORG_ID, String.valueOf(jobId), stepId.toUpperCase()), OUTPUT)
                .statusCode(HttpStatus.BAD_REQUEST.value());
        for (String part : List.of("0", "1000000", "-1", "x", "1.5")) {
            put(executorToken(), partPath(part), OUTPUT).statusCode(HttpStatus.BAD_REQUEST.value());
        }
        put(executorToken(), partPath("999999"), OUTPUT).statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void theIntegrityHeaderIsRequiredAndChecked() {
        put(executorToken(), outputPath(), OUTPUT, null).statusCode(HttpStatus.BAD_REQUEST.value())
                .body("error", equalTo("missing-integrity-header"));
        put(executorToken(), outputPath(), OUTPUT, "abc").statusCode(HttpStatus.BAD_REQUEST.value())
                .body("error", equalTo("missing-integrity-header"));

        String wrong = sha256("something else".getBytes());
        put(executorToken(), outputPath(), OUTPUT, wrong).statusCode(HttpStatus.CONFLICT.value())
                .body("error", equalTo("sha256-mismatch"))
                .body("expected", equalTo(wrong))
                .body("actual", equalTo(sha256(OUTPUT)));
        put(executorToken(), partPath("1"), OUTPUT, wrong).statusCode(HttpStatus.CONFLICT.value());

        assertEquals(0, storageTypeService.getStepOutput(ORG_ID, String.valueOf(jobId), stepId).length);
        assertTrue(storageTypeService.listStepOutputParts(ORG_ID, String.valueOf(jobId), stepId).isEmpty());
    }

    @Test
    void aBodyOverTheLimitIsTooLarge() {
        limitUploadsTo(4);
        put(executorToken(), outputPath(), OUTPUT).statusCode(HttpStatus.PAYLOAD_TOO_LARGE.value());
        put(executorToken(), partPath("1"), OUTPUT).statusCode(HttpStatus.PAYLOAD_TOO_LARGE.value());
        assertEquals(0, storageTypeService.getStepOutput(ORG_ID, String.valueOf(jobId), stepId).length);
    }

    @Test
    void aStepCanStillBeReportedOnByItsOwnToken() {
        // Step writes follow the step, not the job status: the output of the step that made the job wait for
        // approval is uploaded before the job leaves running, but a retry may land after it.
        setStatus(jobId, JobStatus.waitingApproval);
        put(executorToken(), outputPath(), OUTPUT).statusCode(HttpStatus.CREATED.value());
    }
}
