package io.terrakube.api;

import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A context patch spooled through the API by an executor without storage access. */
class ContextSpoolControllerTest extends ExecutorStorageTestSupport {

    private static final byte[] SPOOL = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 0x7b, 0x7d};

    private String spoolPath(String job, String step, String phase) {
        return "/context/v1/" + job + "/step/" + step + "/spool/" + phase;
    }

    private String spoolPath(String phase) {
        return spoolPath(String.valueOf(jobId), stepId, phase);
    }

    private byte[] spooled(String phase) {
        return storageTypeService.getSpooledContextPatch(ORG_ID, String.valueOf(jobId), stepId, phase);
    }

    @Test
    void theSpoolLandsWhereRecoveryReadsItInTheJobsOrganization() {
        put(executorToken(), spoolPath("plan"), SPOOL).statusCode(HttpStatus.CREATED.value()).body(equalTo(""));

        assertArrayEquals(SPOOL, spooled("plan"));
        storageTypeService.deleteSpooledContextPatch(ORG_ID, String.valueOf(jobId), stepId, "plan");
    }

    @Test
    void withoutATokenTheRequestIsUnauthorized() {
        put(null, spoolPath("plan"), SPOOL).statusCode(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    void aRunnerTokenOrAPatOrAnotherJobsTokenIsRefused() {
        int otherJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        for (String token : List.of(runnerToken(), pat(), generateExecutorToken(otherJob))) {
            put(token, spoolPath("apply"), SPOOL).statusCode(HttpStatus.FORBIDDEN.value());
        }
        setStatus(jobId, JobStatus.completed);
        put(executorToken(), spoolPath("apply"), SPOOL).statusCode(HttpStatus.FORBIDDEN.value());
        assertNull(spooled("apply"));
    }

    @Test
    void aStepOfAnotherJobIsNotFound() {
        put(executorToken(), spoolPath(String.valueOf(jobId), UUID.randomUUID().toString(), "plan"), SPOOL)
                .statusCode(HttpStatus.NOT_FOUND.value());
        int otherJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        String foreignStep = newStep(otherJob).getId().toString();
        put(executorToken(), spoolPath(String.valueOf(jobId), foreignStep, "plan"), SPOOL)
                .statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void malformedSegmentsAreBadRequests() {
        for (String phase : List.of("Plan", "plan1", "pl_an")) {
            put(executorToken(), spoolPath(phase), SPOOL).statusCode(HttpStatus.BAD_REQUEST.value());
        }
        put(executorToken(), spoolPath("x1", stepId, "plan"), SPOOL).statusCode(HttpStatus.BAD_REQUEST.value());
        put(executorToken(), spoolPath(String.valueOf(jobId), "step", "plan"), SPOOL).statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void theIntegrityHeaderIsRequiredAndChecked() {
        put(executorToken(), spoolPath("plan"), SPOOL, null).statusCode(HttpStatus.BAD_REQUEST.value())
                .body("error", equalTo("missing-integrity-header"));
        put(executorToken(), spoolPath("plan"), SPOOL, sha256(new byte[0])).statusCode(HttpStatus.CONFLICT.value())
                .body("error", equalTo("sha256-mismatch"));
        assertNull(spooled("plan"));
    }

    @Test
    void aBodyOverTheLimitIsTooLarge() {
        limitUploadsTo(3);
        put(executorToken(), spoolPath("plan"), SPOOL).statusCode(HttpStatus.PAYLOAD_TOO_LARGE.value());
        assertNull(spooled("plan"));
    }
}
