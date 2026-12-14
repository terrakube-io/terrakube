package io.terrakube.api;

import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Plan, plan JSON, state history and plan artifacts an executor without storage access sends and reads. */
class ExecutorStateControllerTest extends ExecutorStorageTestSupport {

    private static final byte[] PLAN = new byte[]{0x50, 0x4b, 0x03, 0x04, 0x00, (byte) 0xff};
    private static final byte[] PLAN_JSON = "{\"format_version\":\"1.2\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ARTIFACTS = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 0x01};
    private static final byte[] STATE_JSON = "{\"values\":{}}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RAW_STATE = "{\"version\":4,\"serial\":7}".getBytes(StandardCharsets.UTF_8);

    private String jobPath(String org, String ws, String job) {
        return "/tfstate/v1/organization/" + org + "/workspace/" + ws + "/job/" + job;
    }

    private String jobPath() {
        return jobPath(ORG_ID, WORKSPACE_ID, String.valueOf(jobId));
    }

    private String stepPath(String object) {
        return jobPath() + "/step/" + stepId + "/" + object;
    }

    @Test
    void planPlanJsonAndArtifactsRoundTripWithTheirChecksum() {
        put(executorToken(), stepPath("plan"), PLAN).statusCode(HttpStatus.CREATED.value()).body(equalTo(""));
        put(executorToken(), stepPath("plan.json"), PLAN_JSON).statusCode(HttpStatus.CREATED.value());
        put(executorToken(), stepPath("artifacts"), ARTIFACTS).statusCode(HttpStatus.CREATED.value());

        // Where the existing read methods (and a central executor) find them.
        String job = String.valueOf(jobId);
        assertArrayEquals(PLAN, storageTypeService.getTerraformPlan(ORG_ID, WORKSPACE_ID, job, stepId));
        assertArrayEquals(PLAN_JSON, storageTypeService.getTerraformPlanJson(ORG_ID, WORKSPACE_ID, job, stepId));
        assertArrayEquals(ARTIFACTS, storageTypeService.getPlanArtifacts(ORG_ID, WORKSPACE_ID, job, stepId));

        for (var object : List.of(new Object[]{"plan", PLAN}, new Object[]{"plan.json", PLAN_JSON},
                new Object[]{"artifacts", ARTIFACTS})) {
            byte[] expected = (byte[]) object[1];
            byte[] body = get(executorToken(), stepPath((String) object[0])).statusCode(HttpStatus.OK.value())
                    .header(SHA_HEADER, sha256(expected))
                    .extract().asByteArray();
            assertArrayEquals(expected, body);
        }
    }

    @Test
    void anotherJobOfTheWorkspaceReadsThePlanButCannotWriteIt() {
        put(executorToken(), stepPath("plan"), PLAN).statusCode(HttpStatus.CREATED.value());
        int driftJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        String driftToken = generateExecutorToken(driftJob);

        get(driftToken, stepPath("plan")).statusCode(HttpStatus.OK.value());
        put(driftToken, stepPath("plan"), PLAN).statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void anAbsentObjectIsNotFound() {
        get(executorToken(), stepPath("plan")).statusCode(HttpStatus.NOT_FOUND.value());
        get(executorToken(), stepPath("plan.json")).statusCode(HttpStatus.NOT_FOUND.value());
        get(executorToken(), stepPath("artifacts")).statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void historyIsStoredWithoutTouchingTheCurrentState() {
        byte[] current = "{\"current\":true}".getBytes(StandardCharsets.UTF_8);
        storageTypeService.saveCurrentTerraformState(ORG_ID, WORKSPACE_ID, current);
        String historyId = UUID.randomUUID().toString();

        put(executorToken(), jobPath() + "/history/" + historyId + "/state.json", STATE_JSON)
                .statusCode(HttpStatus.CREATED.value());
        put(executorToken(), jobPath() + "/history/" + historyId + "/state.raw.json", RAW_STATE)
                .statusCode(HttpStatus.CREATED.value());

        assertArrayEquals(STATE_JSON, storageTypeService.getTerraformStateJson(ORG_ID, WORKSPACE_ID, historyId));
        assertArrayEquals(RAW_STATE, storageTypeService.getTerraformStateJson(ORG_ID, WORKSPACE_ID, historyId + ".raw"));
        assertArrayEquals(current, storageTypeService.getCurrentTerraformState(ORG_ID, WORKSPACE_ID));
    }

    @Test
    void artifactsOfTheJobAreDeleted() {
        put(executorToken(), stepPath("artifacts"), ARTIFACTS).statusCode(HttpStatus.CREATED.value());

        delete(executorToken(), jobPath() + "/artifacts").statusCode(HttpStatus.NO_CONTENT.value());
        get(executorToken(), stepPath("artifacts")).statusCode(HttpStatus.NOT_FOUND.value());
        delete(executorToken(), jobPath() + "/artifacts").statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void withoutATokenTheRequestIsUnauthorized() {
        put(null, stepPath("plan"), PLAN).statusCode(HttpStatus.UNAUTHORIZED.value());
        get(null, stepPath("plan")).statusCode(HttpStatus.UNAUTHORIZED.value());
        put(null, jobPath() + "/history/" + UUID.randomUUID() + "/state.raw.json", RAW_STATE)
                .statusCode(HttpStatus.UNAUTHORIZED.value());
        delete(null, jobPath() + "/artifacts").statusCode(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    void aRunnerTokenOrAPatIsRefused() {
        put(executorToken(), stepPath("plan"), PLAN).statusCode(HttpStatus.CREATED.value());
        for (String token : List.of(runnerToken(), pat())) {
            put(token, stepPath("plan"), PLAN).statusCode(HttpStatus.FORBIDDEN.value());
            get(token, stepPath("plan")).statusCode(HttpStatus.FORBIDDEN.value());
            get(token, stepPath("plan.json")).statusCode(HttpStatus.FORBIDDEN.value());
            get(token, stepPath("artifacts")).statusCode(HttpStatus.FORBIDDEN.value());
            put(token, jobPath() + "/history/" + UUID.randomUUID() + "/state.json", STATE_JSON)
                    .statusCode(HttpStatus.FORBIDDEN.value());
            delete(token, jobPath() + "/artifacts").statusCode(HttpStatus.FORBIDDEN.value());
        }
    }

    @Test
    void aJobThatIsNoLongerExecutingCannotBeWritten() {
        setStatus(jobId, JobStatus.completed);
        put(executorToken(), stepPath("plan"), PLAN).statusCode(HttpStatus.FORBIDDEN.value());
        put(executorToken(), jobPath() + "/history/" + UUID.randomUUID() + "/state.raw.json", RAW_STATE)
                .statusCode(HttpStatus.FORBIDDEN.value());
        delete(executorToken(), jobPath() + "/artifacts").statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void aPathThatDoesNotHoldTogetherIsNotFound() {
        String job = String.valueOf(jobId);
        String otherWorkspace = UUID.randomUUID().toString();
        put(executorToken(), jobPath(ORG_ID, otherWorkspace, job) + "/step/" + stepId + "/plan", PLAN)
                .statusCode(HttpStatus.NOT_FOUND.value());
        put(executorToken(), jobPath(UUID.randomUUID().toString(), WORKSPACE_ID, job) + "/history/"
                + UUID.randomUUID() + "/state.json", STATE_JSON).statusCode(HttpStatus.NOT_FOUND.value());
        put(executorToken(), jobPath() + "/step/" + UUID.randomUUID() + "/artifacts", ARTIFACTS)
                .statusCode(HttpStatus.NOT_FOUND.value());
        get(executorToken(), jobPath() + "/step/" + UUID.randomUUID() + "/plan").statusCode(HttpStatus.NOT_FOUND.value());
        // A job of the workspace that does not exist.
        get(executorToken(), jobPath(ORG_ID, WORKSPACE_ID, "999999999") + "/step/" + stepId + "/plan")
                .statusCode(HttpStatus.NOT_FOUND.value());
        // Reading another workspace is outside the token's reach.
        get(executorToken(), jobPath(ORG_ID, otherWorkspace, job) + "/step/" + stepId + "/plan")
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void malformedSegmentsAreBadRequests() {
        String job = String.valueOf(jobId);
        put(executorToken(), jobPath() + "/history/not-a-uuid/state.json", STATE_JSON).statusCode(HttpStatus.BAD_REQUEST.value());
        put(executorToken(), jobPath() + "/history/" + UUID.randomUUID().toString().toUpperCase() + "/state.raw.json", RAW_STATE)
                .statusCode(HttpStatus.BAD_REQUEST.value());
        put(executorToken(), jobPath(ORG_ID, "ws", job) + "/step/" + stepId + "/plan", PLAN).statusCode(HttpStatus.BAD_REQUEST.value());
        get(executorToken(), jobPath(ORG_ID, WORKSPACE_ID, "0") + "/step/" + stepId + "/plan").statusCode(HttpStatus.BAD_REQUEST.value());
        // A malformed history id does not tell a caller without access anything.
        put(runnerToken(), jobPath() + "/history/not-a-uuid/state.json", STATE_JSON).statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void theIntegrityHeaderIsRequiredAndNothingIsStoredOnAMismatch() {
        String historyId = UUID.randomUUID().toString();
        put(executorToken(), stepPath("plan"), PLAN, null).statusCode(HttpStatus.BAD_REQUEST.value())
                .body("error", equalTo("missing-integrity-header"));
        put(executorToken(), stepPath("plan.json"), PLAN_JSON, sha256(PLAN_JSON).substring(1))
                .statusCode(HttpStatus.BAD_REQUEST.value());

        String wrong = sha256(PLAN_JSON);
        put(executorToken(), stepPath("plan"), PLAN, wrong).statusCode(HttpStatus.CONFLICT.value())
                .body("error", equalTo("sha256-mismatch")).body("expected", equalTo(wrong)).body("actual", equalTo(sha256(PLAN)));
        put(executorToken(), stepPath("artifacts"), ARTIFACTS, wrong).statusCode(HttpStatus.CONFLICT.value());
        put(executorToken(), jobPath() + "/history/" + historyId + "/state.raw.json", RAW_STATE, wrong)
                .statusCode(HttpStatus.CONFLICT.value());

        String job = String.valueOf(jobId);
        assertEquals(0, storageTypeService.getTerraformPlan(ORG_ID, WORKSPACE_ID, job, stepId).length);
        assertEquals(0, storageTypeService.getPlanArtifacts(ORG_ID, WORKSPACE_ID, job, stepId).length);
        assertEquals(0, storageTypeService.getTerraformStateJson(ORG_ID, WORKSPACE_ID, historyId + ".raw").length);
    }

    @Test
    void aBodyOverTheLimitIsTooLarge() {
        limitUploadsTo(2);
        put(executorToken(), stepPath("plan"), PLAN).statusCode(HttpStatus.PAYLOAD_TOO_LARGE.value());
        put(executorToken(), stepPath("artifacts"), ARTIFACTS).statusCode(HttpStatus.PAYLOAD_TOO_LARGE.value());
        assertEquals(0, storageTypeService.getTerraformPlan(ORG_ID, WORKSPACE_ID, String.valueOf(jobId), stepId).length);
    }
}
