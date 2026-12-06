package io.terrakube.executor.service.workspace.security;

import io.terrakube.executor.service.mode.TerraformJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** GHSA-jh8m-j8wq-fx4j: every request to the API is for one job, and the executor knows which. */
class ApiRequestScopeTest {

    private static final String ORG = "0b21ba4c-b1f8-4b65-9e5a-6f6a5b4a2a10";
    private static final String STEP = "c1f2f6a0-4b1c-4a55-8d0e-3a1c9b8f7e21";

    @AfterEach
    void clear() {
        JobContextHolder.clear();
    }

    @Test
    void theJobIsReadFromTheRequestPath() {
        assertEquals(new ApiRequestScope.Scope(ORG, "42", null),
                ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job/42"));
        assertEquals(new ApiRequestScope.Scope(ORG, "42", null),
                ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job/42?include=step"));
        assertEquals(new ApiRequestScope.Scope(ORG, "42", STEP),
                ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job/42/step/" + STEP));
        assertEquals(new ApiRequestScope.Scope(ORG, "42", null),
                ApiRequestScope.resolve("/version/v1/organization/" + ORG + "/job/42"));
        assertEquals(new ApiRequestScope.Scope(null, "42", null), ApiRequestScope.resolve("/context/v1/42"));
        assertEquals(new ApiRequestScope.Scope(null, "42", null), ApiRequestScope.resolve("/context/v1/42/patch"));
        assertEquals(new ApiRequestScope.Scope(null, "42", null),
                ApiRequestScope.resolve("/logs/42/setup-consumer-groups"));
        // The prefix of a single-domain deployment does not matter
        assertEquals(new ApiRequestScope.Scope(ORG, "42", null),
                ApiRequestScope.resolve("https://terrakube.example.com/api/api/v1/organization/" + ORG + "/job/42"));
    }

    @Test
    void aPathWithoutAJobHasNoScopeOfItsOwn() {
        assertNull(ApiRequestScope.resolve("/api/v1/organization"));
        assertNull(ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/workspace/ws-1"));
        assertNull(ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/workspace/ws-1/history"));
        assertNull(ApiRequestScope.resolve("/logs"));
        // A job id is a number: nothing else in that place is taken for one
        assertNull(ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job/42abc"));
        assertNull(ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job"));
        assertNull(ApiRequestScope.resolve(null));
    }

    @Test
    void aRequestWithoutAJobInItsPathIsForTheJobTheThreadRuns() {
        TerraformJob running = new TerraformJob();
        running.setOrganizationId(ORG);
        running.setWorkspaceId("ws-1");
        running.setJobId("7");
        running.setStepId(STEP);
        JobContextHolder.set(running);

        assertEquals(new ApiRequestScope.Scope(ORG, "7", STEP),
                ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/workspace/ws-1/history"));
        // The path still wins: the token is for the job the request is about
        assertEquals(new ApiRequestScope.Scope(ORG, "42", null),
                ApiRequestScope.resolve("/api/v1/organization/" + ORG + "/job/42"));
    }

    @Test
    void aJobSetAroundACallWinsOverTheJobTheThreadRunsAndIsGoneAfterwards() {
        TerraformJob running = new TerraformJob();
        running.setJobId("7");
        JobContextHolder.set(running);

        String during = ApiRequestScope.callForJob(null, "9", () -> ApiRequestScope.resolve("/logs").jobId());
        assertEquals("9", during);
        assertEquals("7", ApiRequestScope.resolve("/logs").jobId());

        JobContextHolder.clear();
        ApiRequestScope.runForJob(ORG, "9", () -> assertEquals(new ApiRequestScope.Scope(ORG, "9", null),
                ApiRequestScope.resolve("/logs")));
        assertNull(ApiRequestScope.resolve("/logs"));
    }

    @Test
    void aRunningJobWithoutAnIdIsNoScope() {
        JobContextHolder.set(new TerraformJob());

        assertNull(ApiRequestScope.resolve("/logs"));
    }
}
