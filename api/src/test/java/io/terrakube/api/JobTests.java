package io.terrakube.api;

import org.apache.calcite.avatica.util.Base64;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import graphql.AssertException;
import io.terrakube.api.repository.PolicyEvaluationRepository;
import io.terrakube.api.repository.PolicyOverrideRepository;
import io.terrakube.api.repository.PolicySetRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.policy.PolicyEnforcementLevel;
import io.terrakube.api.rs.policy.PolicyEvaluation;
import io.terrakube.api.rs.policy.PolicyEvaluationStatus;
import io.terrakube.api.rs.policy.PolicyOverride;
import io.terrakube.api.rs.policy.PolicySet;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.Workspace;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.quartz.impl.matchers.GroupMatcher;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;
import static com.github.tomakehurst.wiremock.client.WireMock.*;

class JobTests extends ServerApplicationTests {
    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Autowired
    PolicyEvaluationRepository policyEvaluationRepository;

    @Autowired
    PolicyOverrideRepository policyOverrideRepository;

    @Autowired
    PolicySetRepository policySetRepository;

    Workspace workspace;
    Organization organization;

    @BeforeAll
    public void setupSuite() {
        organization = organizationRepository.getReferenceById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8"));

        stubFor(post(urlPathEqualTo("/api/v1/terraform-rs"))
                .willReturn(aResponse()
                        .withStatus(HttpStatus.ACCEPTED.value())
                        .withBody("")));
}

    @BeforeEach
    public void setup() throws Exception {
        MockitoAnnotations.openMocks(this);
        // Jobs left by earlier tests call these shared mocks; stub with Quartz paused so none of them
        // runs mid-stubbing. Resume right after: the tests in this class need jobs to progress.
        pauseScheduler();
        try {
            doReturn(valueOperations).when(redisTemplate).opsForValue();
            // ScheduleJob.runExecution now takes this lock around every job run, not just dispatch -
            // an unstubbed mock defaults to null/false, which would fail-closed and block every job
            // in this class from ever progressing.
            when(valueOperations.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        } finally {
            resumeScheduler();
        }
        wireMockServer.resetAll();

        workspace = new Workspace();
        workspace.setName(UUID.randomUUID().toString());
        workspace.setSource("https://github.com/terrakube-io/terrakube-docker-compose.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.2.5");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);
    }

    @AfterEach
    public void tearDown() {
        devsManageJobs(false);
        workspace.setDeleted(true);
        workspaceRepository.save(workspace);
    }

    private Team devsManageJobs(boolean canManage) {
        Team team = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7")).get();
        team.setManageJob(canManage);
        team.setPlanJob(canManage);
        team.setApproveJob(canManage);
        // Set role to "custom" so that boolean flags are respected by RbacV2Service
        team.setRole("custom");
        return teamRepository.save(team);
    }

    private String workspaceLockPayload(boolean isLocked) {
        return String.format("{\n" +
                "  \"data\": {\n" +
                "    \"type\": \"workspace\",\n" +
                "    \"id\": \"%s\",\n" +
                "    \"attributes\": {\n" +
                "      \"locked\": \"%b\"\n" +
                "    }\n" +
                "  }\n" +
                "}", workspace.getId(), isLocked);
    }

    private String jobDefinition(String templateRef) {
        return String.format("{\n" +
                "  \"data\": {\n" +
                "    \"type\": \"job\",\n" +
                "    \"attributes\": {\n" +
                "      \"templateReference\": \"%s\"\n" +
                "    },\n" +
                "    \"relationships\":{\n" +
                "        \"workspace\":{\n" +
                "            \"data\":{\n" +
                "                \"type\": \"workspace\",\n" +
                "                \"id\": \"%s\"\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "  }\n" +
                "}", templateRef, workspace.getId().toString());
    }

    private String statusChangePayload(String jobId, JobStatus status) {
        return String.format(
                "{\"data\": {\"type\": \"job\", \"id\": \"%s\", \"attributes\": {\"status\": \"%s\"}}}",
                jobId,
                status.toString()
        );
    }

    private String createJob(String jobDefinition) {
        String jobId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(jobDefinition)
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job")
                .then()
                .extract()
                .path("data.id");
        return jobId;
    }

    private Template createTemplate(String tcl) {
        Template template = new Template();
        template.setName("ze-template");
        template.setTcl(Base64.encodeBytes(tcl.getBytes()));
        template.setOrganization(organization);
        return templateRepository.save(template);
    }

    private void awaitJobStatus(String jobId, JobStatus status, Duration timeout) {
        Instant deadline = Instant.now().plusMillis(timeout.toMillis());
        while(Instant.now().isBefore(deadline)) {
            Optional<Job> maybeJob = jobRepository.findById(Integer.parseInt(jobId));
            if(maybeJob.filter(job -> status.equals(job.getStatus())).isPresent()) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {}
        }
        throw new AssertException(String.format("Timeout waiting for job %s to reach status %s", jobId, status));
    }

    /**
     * Stops the scheduler from working on a job, so a test can set its status directly.
     * Removes every Quartz job for it and waits until no run of it is in progress;
     * otherwise a run that loaded the job earlier saves it back over the test's status.
     */
    private void detachFromScheduler(String jobId) throws SchedulerException {
        String name = ScheduleJobService.PREFIX_JOB_CONTEXT + jobId;
        Instant deadline = Instant.now().plusSeconds(10);
        while (Instant.now().isBefore(deadline)) {
            boolean running = false;
            for (JobExecutionContext context : scheduler.getCurrentlyExecutingJobs()) {
                running |= isJobContext(context.getJobDetail().getKey(), name);
            }
            boolean scheduled = false;
            for (JobKey key : scheduler.getJobKeys(GroupMatcher.anyJobGroup())) {
                if (isJobContext(key, name)) {
                    scheduled = true;
                    try {
                        scheduler.deleteJob(key);
                    } catch (SchedulerException e) {
                        // Quartz removed or fired the trigger at the same moment; the next pass re-checks.
                    }
                }
            }
            if (!running && !scheduled) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertException(String.format("Timeout detaching job %s from the scheduler", jobId));
    }

    private static boolean isJobContext(JobKey key, String name) {
        return key.getName().equals(name) || key.getName().startsWith(name + "_");
    }

    @Test
    void createJobAsOrgMember() {
        devsManageJobs(true);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"))
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/")
                .then()
                .assertThat()
                .body("data.attributes.templateReference", IsEqual.equalTo("2db36f7c-f549-4341-a789-315d47eb061d"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value())
                .extract()
                .path("data.id");
   }

    // Dates must keep (at least) second precision so the UI can compute accurate relative
    // times; minute-truncated timestamps made it show "42 seconds ago" for jobs that were
    // just triggered (issue #2787).
    @Test
    void jsonApiDatesKeepSecondPrecision() {
        devsManageJobs(true);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"))
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/")
                .then()
                .assertThat()
                .body("data.attributes.createdDate", matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z"))
                .body("data.attributes.updatedDate", matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z"))
                .statusCode(HttpStatus.CREATED.value());
    }

    // GraphQL dates go through Elide's ISO8601 date serde, whose default pattern truncates to
    // minute precision (yyyy-MM-dd'T'HH:mm'Z'). The workspace list in the UI reads lastJobDate
    // through this exact query path, so "Last run X ago" was computed from the top of the
    // minute (issue #2787). ElideSerdeConfiguration overrides the pattern to keep seconds.
    @Test
    void graphQlDatesKeepSecondPrecision() {
        workspace.setLastJobDate(Date.from(Instant.parse("2026-01-15T10:20:42Z")));
        workspace = workspaceRepository.save(workspace);

        String query = "{ \"query\": \"{ organization(ids: [\\\"d9b58bd3-f3fc-4056-a026-1163297e80a8\\\"]) { edges { node { "
                + "workspace(ids: [\\\"" + workspace.getId() + "\\\"]) { edges { node { lastJobDate } } } } } } }\" }";

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/json")
                .body(query)
                .when()
                .post("/graphql/api/v1")
                .then()
                .assertThat()
                .statusCode(HttpStatus.OK.value())
                .body("data.organization.edges[0].node.workspace.edges[0].node.lastJobDate",
                        IsEqual.equalTo("2026-01-15T10:20:42Z"));
    }

    @Test
    void createJobLockedWorkspace() {
        devsManageJobs(true);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(workspaceLockPayload(true))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + workspace.getId())
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());

        createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(workspaceLockPayload(false))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + workspace.getId())
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    public void jobCancellationRequiresManageJobPermission() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));
        var cancelled = meters.get("terrakube.job.outcomes").tags("trigger", "UI", "outcome", "cancelled").counter();
        double initial = cancelled.count();

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.cancelled))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.NO_CONTENT.value());
        assertEquals(initial + 1, cancelled.count());

        devsManageJobs(false);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.cancelled))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.FORBIDDEN.value());
        assertEquals(initial + 1, cancelled.count());
    }

    @Test
    public void executorCanUpdateJobStatusAndApprovalTeam() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));

        Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        Step activeStep = new Step();
        activeStep.setJob(job);
        activeStep.setName("terraformPlan");
        activeStep.setStatus(JobStatus.running);
        activeStep.setStepNumber(100);
        activeStep = stepRepository.save(activeStep);

        java.util.Map<String, Object> claims = new java.util.HashMap<>();
        claims.put("workspaceId", workspace.getId().toString());
        claims.put("jobId", jobId);
        claims.put("organizationId", "d9b58bd3-f3fc-4056-a026-1163297e80a8");
        claims.put("stepId", activeStep.getId().toString());
        String runnerToken = generateSystemToken("TerrakubeInternal (EXECUTOR)", claims);

        // GHSA-jh8m-j8wq-fx4j: the runner token is in the hands of the code the step runs. It reads its job, but
        // it does not report on it, name its approvers, or change what the steps after an approval run.
        given()
                .headers("Authorization", "Bearer " + runnerToken)
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.OK.value());
        for (String attributes : new String[] {
                "\"status\":\"running\"",
                "\"status\":\"pending\"",
                "\"status\":\"completed\"",
                "\"status\":\"waitingApproval\",\"approvalTeam\":\"TERRAKUBE_DEVELOPERS\"",
                "\"approvalTeam\":\"\"",
                "\"commitId\":\"0000000\"",
                "\"overrideBranch\":\"attacker\"",
                "\"terraformPlan\":\"https://attacker.example.com/plan\"",
                "\"terraformPlanArtifacts\":\"https://attacker.example.com/artifacts\"",
                "\"refresh\":false"}) {
            given()
                    .headers("Authorization", "Bearer " + runnerToken, "Content-Type", "application/vnd.api+json")
                    .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{%s}}}", jobId, attributes))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
        // Nor does it complete its own step, which would send the next one to an executor
        given()
                .headers("Authorization", "Bearer " + runnerToken, "Content-Type", "application/vnd.api+json")
                .body(String.format("{\"data\":{\"type\":\"step\",\"id\":\"%s\",\"attributes\":{\"status\":\"completed\"}}}", activeStep.getId()))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId + "/step/" + activeStep.getId())
                .then()
                .statusCode(HttpStatus.FORBIDDEN.value());
        assertEquals(JobStatus.pending, jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getStatus());
        assertEquals(JobStatus.running, stepRepository.findById(activeStep.getId()).orElseThrow().getStatus());

        // The executor daemon reports that the job runs
        given()
                .headers("Authorization", "Bearer " + generateExecutorToken(Integer.parseInt(jobId)), "Content-Type", "application/vnd.api+json")
                .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{\"status\":\"running\",\"commitId\":\"123\"}}}", jobId))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());

        // The executor daemon reports that the plan has to be approved, and by whom
        String executorToken = generateExecutorToken(Integer.parseInt(jobId));
        given()
                .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{\"status\":\"waitingApproval\",\"approvalTeam\":\"TERRAKUBE_DEVELOPERS\"}}}", jobId))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
        assertEquals("TERRAKUBE_DEVELOPERS", jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getApprovalTeam());

        // Neither token approves the run it executes, and neither takes it out of the wait by reporting it
        // pending or finished: only a member of the approval team decides
        for (String internalToken : new String[] {runnerToken, executorToken}) {
            for (JobStatus decided : new JobStatus[] {JobStatus.approved, JobStatus.pending, JobStatus.completed, JobStatus.rejected}) {
                given()
                        .headers("Authorization", "Bearer " + internalToken, "Content-Type", "application/vnd.api+json")
                        .body(statusChangePayload(jobId, decided))
                        .when()
                        .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                        .then()
                        .statusCode(HttpStatus.FORBIDDEN.value());
                assertEquals(JobStatus.waitingApproval, jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getStatus());
            }
        }

        // While the run waits, the executor token changes nothing else on it either: not the plan a person is
        // about to approve, its artifacts, the commit, the branch or the approvers.
        assertExecutorWritesNothingOn(jobId, executorToken);
        Job waiting = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals("TERRAKUBE_DEVELOPERS", waiting.getApprovalTeam());
        assertEquals("123", waiting.getCommitId());
        org.junit.jupiter.api.Assertions.assertNull(waiting.getTerraformPlan());
        org.junit.jupiter.api.Assertions.assertNull(waiting.getTerraformPlanArtifacts());
        org.junit.jupiter.api.Assertions.assertNull(waiting.getOverrideBranch());
    }

    // GHSA-jh8m-j8wq-fx4j: the executor writes a job while it is executing. The request that completes a plan
    // changes the status and records the plan with it; once the job is finished the same token writes nothing.
    @Test
    public void theExecutorTokenWritesAJobOnlyWhileItIsExecuting() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));
        String executorToken = generateExecutorToken(Integer.parseInt(jobId));

        given()
                .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.running))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());

        // The status comes first in the request and the job is finished by it: the fields after it are
        // still written, because the job was running when the request read it
        given()
                .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{\"status\":\"completed\","
                        + "\"planChanges\":false,\"output\":\"done\",\"terraformPlan\":\"https://storage.example.com/plan\","
                        + "\"commitId\":\"456\"}}}", jobId))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
        Job finished = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.completed, finished.getStatus());
        assertEquals("https://storage.example.com/plan", finished.getTerraformPlan());
        assertEquals("done", finished.getOutput());
        assertEquals("456", finished.getCommitId());

        assertExecutorWritesNothingOn(jobId, executorToken);
        finished = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals("https://storage.example.com/plan", finished.getTerraformPlan());
        assertEquals("done", finished.getOutput());
        assertEquals("456", finished.getCommitId());
        org.junit.jupiter.api.Assertions.assertNull(finished.getTerraformPlanArtifacts());

        // It still reads the job
        given()
                .headers("Authorization", "Bearer " + executorToken)
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.OK.value());

        // The same holds in every status in which nothing is executing, however the run got there
        for (JobStatus held : new JobStatus[] {JobStatus.waitingApproval, JobStatus.failed, JobStatus.rejected,
                JobStatus.cancelled, JobStatus.noChanges, JobStatus.notExecuted, JobStatus.unknown}) {
            setStatus(jobId, held);
            assertExecutorWritesNothingOn(jobId, executorToken);
            // Nor with the status it already has in the same request, or after the other fields
            for (String attributes : new String[] {
                    "\"status\":\"" + held + "\",\"terraformPlan\":\"https://attacker.example.com/plan\"",
                    "\"terraformPlan\":\"https://attacker.example.com/plan\",\"status\":\"" + held + "\""}) {
                given()
                        .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                        .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{%s}}}", jobId, attributes))
                        .when()
                        .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                        .then()
                        .statusCode(HttpStatus.FORBIDDEN.value());
            }
            assertEquals("https://storage.example.com/plan",
                    jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getTerraformPlan());
        }

        // An approved run is dispatched again: the executor that takes its apply reports it running, and it
        // does not matter where in the request the status stands
        setStatus(jobId, JobStatus.approved);
        given()
                .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{\"commitId\":\"789\",\"status\":\"running\"}}}", jobId))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
        Job applying = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.running, applying.getStatus());
        assertEquals("789", applying.getCommitId());
    }

    private void setStatus(String jobId, JobStatus status) {
        Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        job.setStatus(status);
        jobRepository.saveAndFlush(job);
    }

    // Every field of a job the executor token could otherwise write, each in a request that leaves the status alone
    private void assertExecutorWritesNothingOn(String jobId, String executorToken) {
        for (String attributes : new String[] {
                "\"terraformPlan\":\"https://attacker.example.com/plan\"",
                "\"terraformPlanArtifacts\":\"https://attacker.example.com/artifacts\"",
                "\"terraformPlanArtifactsChecksum\":\"0000\"",
                "\"approvalTeam\":\"\"",
                "\"commitId\":\"0000000\"",
                "\"overrideBranch\":\"attacker\"",
                "\"output\":\"rewritten\"",
                "\"comments\":\"rewritten\"",
                "\"planChanges\":false",
                "\"refresh\":false"}) {
            given()
                    .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                    .body(String.format("{\"data\":{\"type\":\"job\",\"id\":\"%s\",\"attributes\":{%s}}}", jobId, attributes))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
    }

    // GHSA-jh8m-j8wq-fx4j: the executor service token of one job changes nothing on another job
    @Test
    public void theExecutorTokenOfAnotherJobCannotUpdateAJob() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));
        String otherJobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));

        // Refused as forbidden or as not found, depending on whether the token can see the organization at all
        org.hamcrest.Matcher<Integer> refused = org.hamcrest.Matchers.anyOf(
                org.hamcrest.Matchers.is(HttpStatus.FORBIDDEN.value()), org.hamcrest.Matchers.is(HttpStatus.NOT_FOUND.value()));
        for (String token : new String[] {generateExecutorToken(Integer.parseInt(otherJobId)), generateExecutorToken()}) {
            given()
                    .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                    .body(statusChangePayload(jobId, JobStatus.running))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .statusCode(refused);
            given()
                    .headers("Authorization", "Bearer " + token)
                    .when()
                    .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .statusCode(refused);
        }
        // Its own job is still within reach of the first token
        given()
                .headers("Authorization", "Bearer " + generateExecutorToken(Integer.parseInt(otherJobId)))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + otherJobId)
                .then()
                .statusCode(HttpStatus.OK.value());
        assertEquals(JobStatus.pending, jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getStatus());
    }


    @Test
    public void executorCannotMoveACancelledJobOn() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));

        // The run was cancelled after it had already been handed to an executor.
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.cancelled))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());

        // The token the executor's API client sends with its status updates.
        String runnerToken = generateExecutorToken(Integer.parseInt(jobId));

        for (JobStatus reported : new JobStatus[] {JobStatus.running, JobStatus.completed}) {
            given()
                    .headers("Authorization", "Bearer " + runnerToken, "Content-Type", "application/vnd.api+json")
                    .body(statusChangePayload(jobId, reported))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .statusCode(HttpStatus.CONFLICT.value());
            assertEquals(JobStatus.cancelled, jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getStatus());
        }
    }

    @Test
    public void appointedTeamCanApproveJobWithoutManageJobPermission() throws InterruptedException {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: TERRAKUBE_DEVELOPERS\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);

        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.NO_CONTENT.value());

        given()
                .header("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .get("/api/v1/organization/" + organization.getId() + "/job/" + jobId)
                .then().statusCode(HttpStatus.OK.value())
                .body("data.attributes.approvedBy", IsEqual.equalTo("test@terrakube.io"))
                .body("data.attributes.approvedAt", matchesPattern("\\d{4}-\\d{2}-\\d{2}T.*Z"));
        Job approved = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals("test@terrakube.io", approved.getApprovedBy());
        assertNotNull(approved.getApprovedAt());
    }

    @Test
    void approvalMetadataCannotBeForged() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));
        for (String field : new String[] {"approvedBy", "approvedAt"}) {
            String value = field.equals("approvedBy") ? "forged@example.com" : "2026-01-01T00:00:00Z";
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                            "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"job\",\"id\":\"" + jobId
                            + "\",\"attributes\":{\"" + field + "\":\"" + value + "\"}}}")
                    .patch("/api/v1/organization/" + organization.getId() + "/job/" + jobId)
                    .then().statusCode(HttpStatus.FORBIDDEN.value());
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                            "Content-Type", "application/vnd.api+json")
                    .body(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d")
                            .replace("\"templateReference\":", "\"" + field + "\":\"" + value
                                    + "\",\"templateReference\":"))
                    .post("/api/v1/organization/" + organization.getId() + "/job")
                    .then().statusCode(HttpStatus.FORBIDDEN.value());
        }
    }

    @Test
    public void approvalIsRefusedWhileASoftPolicyViolationIsNotOverridden() throws InterruptedException {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: TERRAKUBE_DEVELOPERS\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);
        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));
        Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        PolicyEvaluation evaluation = new PolicyEvaluation();
        evaluation.setJob(job);
        evaluation.setStep(stepRepository.findFirstByJobIdOrderByStepNumber(job.getId()).orElseThrow());
        evaluation.setStatus(PolicyEvaluationStatus.PASSED);
        evaluation.setSoftMandatoryViolations(1);
        evaluation = policyEvaluationRepository.save(evaluation);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.CONFLICT.value());
        Job refused = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.waitingApproval, refused.getStatus());
        assertNull(refused.getApprovedBy());

        PolicyOverride override = new PolicyOverride();
        override.setEvaluation(evaluation);
        override.setOverriddenBy("test@terrakube.io");
        override.setOverriddenAt(new Date());
        override.setJustification("accepted risk");
        policyOverrideRepository.save(override);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    public void softPolicyViolationCanBeOverriddenViaEndpointAndApproved() throws InterruptedException {
        PolicySet policySet = new PolicySet();
        policySet.setName("soft-policy-" + UUID.randomUUID());
        policySet.setEnforcementLevel(PolicyEnforcementLevel.SOFT_MANDATORY);
        policySet.setOverrideTeam("TERRAKUBE_DEVELOPERS");
        policySet.setOrganization(organization);
        policySet = policySetRepository.save(policySet);

        try {
            Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: TERRAKUBE_DEVELOPERS\n");

            devsManageJobs(true);
            String jobId = createJob(jobDefinition(template.getId().toString()));
            devsManageJobs(false);
            awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));
            Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
            PolicyEvaluation evaluation = new PolicyEvaluation();
            evaluation.setJob(job);
            evaluation.setStep(stepRepository.findFirstByJobIdOrderByStepNumber(job.getId()).orElseThrow());
            evaluation.setStatus(PolicyEvaluationStatus.FAILED);
            evaluation.setSoftMandatoryViolations(1);
            evaluation = policyEvaluationRepository.save(evaluation);

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\"justification\":\"accepted risk\"}")
                    .when()
                    .post("/remote/tfe/v2/policy-checks/" + evaluation.getId() + "/actions/override")
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.OK.value());

            PolicyOverride savedOverride = policyOverrideRepository.findByEvaluation(evaluation).orElseThrow();
            assertNotNull(savedOverride.getId());
            assertEquals("accepted risk", savedOverride.getJustification());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body(statusChangePayload(jobId, JobStatus.approved))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        } finally {
            policySetRepository.deleteById(policySet.getId());
        }
    }

    @Test
    public void approvalIsRefusedForAHardPolicyViolationEvenWithAnOverride() throws InterruptedException {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: TERRAKUBE_DEVELOPERS\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);
        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));
        Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        PolicyEvaluation evaluation = new PolicyEvaluation();
        evaluation.setJob(job);
        evaluation.setStep(stepRepository.findFirstByJobIdOrderByStepNumber(job.getId()).orElseThrow());
        evaluation.setStatus(PolicyEvaluationStatus.FAILED);
        evaluation.setHardMandatoryViolations(1);
        evaluation = policyEvaluationRepository.save(evaluation);
        PolicyOverride override = new PolicyOverride();
        override.setEvaluation(evaluation);
        override.setOverriddenBy("test@terrakube.io");
        override.setOverriddenAt(new Date());
        override.setJustification("not allowed to count");
        policyOverrideRepository.save(override);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.CONFLICT.value());
    }

    @Test
    public void approvalIsRefusedForAJobThatIsNotWaitingForApproval() throws SchedulerException {
        devsManageJobs(true);
        // This tests the approval hook, not scheduling: Quartz must not race the status assertion.
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(organization);
        job.setStatus(JobStatus.running);
        job = jobRepository.saveAndFlush(job);
        String jobId = Integer.toString(job.getId());

        try {
            // Approval permissions apply only to waitingApproval -> approved/rejected transitions.
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body(statusChangePayload(jobId, JobStatus.approved))
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                    .then()
                    .assertThat()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            Job refused = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
            assertEquals(JobStatus.running, refused.getStatus());
            assertNull(refused.getApprovedBy());
            assertNull(refused.getApprovedAt());
        } finally {
            jobRepository.deleteById(Integer.parseInt(jobId));
        }
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"completed", "cancelled"})
    void failedJobStatusCannotBeRewrittenByAnApprover(JobStatus requestedStatus) throws SchedulerException {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));
        detachFromScheduler(jobId);
        Job job = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        job.setStatus(JobStatus.failed);
        jobRepository.save(job);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, requestedStatus))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.FORBIDDEN.value());

        Job refused = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.failed, refused.getStatus());
    }

    @Test
    public void aJobCannotBeCreatedAsApproved() {
        devsManageJobs(true);
        String body = jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d")
                .replace("\"templateReference\":", "\"status\":\"approved\",\"templateReference\":");

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(body)
                .post("/api/v1/organization/" + organization.getId() + "/job")
                .then()
                .statusCode(HttpStatus.CONFLICT.value());
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"waitingApproval", "completed", "failed", "cancelled"})
    public void aJobCannotBeCreatedWithAnyNonPendingStatus(JobStatus initialStatus) {
        devsManageJobs(true);
        long before = jobRepository.count();
        String body = jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d")
                .replace("\"templateReference\":", "\"status\":\"" + initialStatus.name() + "\",\"templateReference\":");

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(body)
                .post("/api/v1/organization/" + organization.getId() + "/job")
                .then()
                .statusCode(HttpStatus.CONFLICT.value());

        assertEquals(before, jobRepository.count());
    }

    @Test
    public void nullStatusUpdateOnWaitingApprovalDoesNotCrashWithServerError() {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);

        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"job\",\"id\":\"" + jobId + "\",\"attributes\":{\"status\":null}}}")
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.FORBIDDEN.value());

        Job unchanged = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.waitingApproval, unchanged.getStatus());
    }

    @Test
    public void onlyAppointedTeamCanApprove() {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: OTHER_TEAM\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);

        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.FORBIDDEN.value());
        Job denied = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertNull(denied.getApprovedBy());
        assertNull(denied.getApprovedAt());
    }

    @Test
    public void anyoneCanApproveFlowsWithoutTeam() throws InterruptedException {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n");

        devsManageJobs(true);
        String jobId = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);

        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + jobId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void tclAttributeIsExcludedFromElide() {
        devsManageJobs(true);
        String jobId = createJob(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d"));

        // 1. Verify GET /job does not expose tcl in attributes
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/" + organization.getId() + "/job/" + jobId)
                .then()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.tcl", org.hamcrest.Matchers.nullValue());

        // 2. Verify PATCH /job with tcl attribute is rejected by Elide (404 Not Found: unknown attribute)
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"job\",\"id\":\"" + jobId
                        + "\",\"attributes\":{\"tcl\":\"ZmxvdzogW10=\"}}}")
                .patch("/api/v1/organization/" + organization.getId() + "/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());

        // 3. Verify POST /job with tcl attribute is rejected by Elide (404 Not Found: unknown attribute)
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body(jobDefinition("2db36f7c-f549-4341-a789-315d47eb061d")
                        .replace("\"templateReference\":", "\"tcl\":\"ZmxvdzogW10=\",\"templateReference\":"))
                .post("/api/v1/organization/" + organization.getId() + "/job")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    public void aNewRunBehindARunWaitingForApprovalKeepsTheWorkspaceWaiting() throws InterruptedException {
        Template template = createTemplate("flow:\n- name: Approve\n  type: approval\n  team: TERRAKUBE_DEVELOPERS\n");

        devsManageJobs(true);
        String first = createJob(jobDefinition(template.getId().toString()));
        awaitJobStatus(first, JobStatus.waitingApproval, Duration.ofSeconds(10));
        String second = createJob(jobDefinition(template.getId().toString()));
        devsManageJobs(false);

        assertEquals(JobStatus.pending, jobRepository.findById(Integer.parseInt(second)).orElseThrow().getStatus());
        assertEquals(JobStatus.waitingApproval,
                workspaceRepository.findById(workspace.getId()).orElseThrow().getLastJobStatus());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(first, JobStatus.rejected))
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/job/" + first)
                .then().statusCode(HttpStatus.NO_CONTENT.value());

        // the rejected run no longer holds the queue, so the workspace shows the run behind it. That run is
        // dispatched at once and can already be further along, so any status that holds the queue is right.
        JobStatus shown = workspaceRepository.findById(workspace.getId()).orElseThrow().getLastJobStatus();
        assertTrue(JobStatus.holdingTheQueue().contains(shown), "the workspace shows " + shown);
    }
}
