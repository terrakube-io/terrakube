package io.terrakube.api;

import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import io.terrakube.api.plugin.notification.DriftNotificationService;
import io.terrakube.api.plugin.notification.NotificationDispatchService;
import io.terrakube.api.plugin.scheduler.drift.DriftRecordingService;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.notification.NotificationTrigger;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import org.springframework.transaction.support.TransactionTemplate;
import io.terrakube.api.plugin.scheduler.reconciliation.JobReconciliationService;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import io.terrakube.api.plugin.context.InMemoryContextWriteLock;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.scheduler.drift.DriftCheckService;
import io.terrakube.api.plugin.scheduler.drift.WorkspaceDriftDispatchService;
import io.terrakube.api.plugin.scheduler.drift.WorkspaceDriftEvaluationJob;
import io.terrakube.api.plugin.scheduler.drift.WorkspaceDriftJobWriter;
import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;

/**
 * The executor sends the final plan snapshot of a run to the context. The API counts what the plan changes on the job,
 * and when the run is a scheduled plain plan that then finishes well, that is a drift check and the workspace shows the
 * result. A run that fails, or plans a destroy, says nothing.
 */
class DriftCheckIntegrationTest extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String WORKSPACE_ID = "5ed411ca-7ab8-4d2f-b591-02d0d5788afc";

    // Built like the executor's revisions (execution epoch * 1,000,000 + seq).
    private long revision = System.currentTimeMillis() * 1_000_000;

    @Autowired
    private WorkspaceJobStatusService workspaceJobStatusService;
    @Autowired
    private DriftCheckService driftCheckService;
    @Autowired
    private DriftRecordingService driftRecording;
    @MockitoSpyBean
    private DriftNotificationService driftNotifications;
    @MockitoBean
    private NotificationDispatchService notificationDispatch;
    @Autowired
    private WorkspaceDriftDispatchService workspaceDriftDispatchService;
    @Autowired
    private Scheduler scheduler;
    @Autowired
    private io.terrakube.api.repository.NotificationConfigurationRepository notificationConfigurationRepository;
    @Autowired
    private io.terrakube.api.repository.NotificationTriggerRepository notificationTriggerRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobReconciliationService reconciliation;
    @Autowired
    private TransactionTemplate transactions;

    private Template planOnly;
    private Template planAndApply;
    private Template planDestroy;

    private Template template(String name, String flow) {
        Template template = new Template();
        template.setName(name + "-" + UUID.randomUUID());
        template.setTcl(Base64.getEncoder().encodeToString(flow.getBytes()));
        template.setOrganization(organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow());
        return templateRepository.save(template);
    }

    @BeforeEach
    void templatesAndLock() {
        MockitoAnnotations.openMocks(this);
        InMemoryContextWriteLock.stub(redisTemplate, valueOperations);
        planOnly = template("drift-plan-only", "flow:\n- type: terraformPlan\n  step: 100\n");
        planAndApply = template("drift-plan-apply", "flow:\n- type: terraformPlan\n  step: 100\n- type: terraformApply\n  step: 200\n");
        planDestroy = template("drift-plan-destroy", "flow:\n- type: terraformPlanDestroy\n  step: 100\n");
    }

    @AfterEach
    void restore() throws SchedulerException {
        try {
            restoreWorkspaceAndTemplates();
        } finally {
            resumeScheduler();
        }
    }

    private void restoreWorkspaceAndTemplates() {
        // The drift columns are not written by an entity save, so they are cleared with the statement that owns them.
        jdbcTemplate.update("update workspace set drift_status = null, drift_first_seen = null, "
                + "drift_last_checked = null, drift_job_id = null, drift_add = null, drift_change = null, "
                + "drift_destroy = null, drift_consecutive_failures = 0, drift_auto_paused = false where id = ?", WORKSPACE_ID);
        templateRepository.deleteById(planOnly.getId());
        templateRepository.deleteById(planAndApply.getId());
        templateRepository.deleteById(planDestroy.getId());
    }

    private record Run(Job job, UUID stepId) {
    }

    private Run run(String via, Template template) {
        return run(via, template, workspace());
    }

    private Run run(String via, Template template, Workspace workspace) {
        Job job = new Job();
        job.setStatus(JobStatus.running);
        job.setVia(via);
        job.setTemplateReference(template.getId().toString());
        // What the run executes is the flow stored on it when it started, not the template as it is later.
        job.setTcl(template.getTcl());
        job.setOrganization(workspace.getOrganization());
        job.setWorkspace(workspace);
        job = jobRepository.saveAndFlush(job);
        Step step = new Step();
        step.setJob(job);
        step.setName("terraformPlan");
        step.setStatus(JobStatus.running);
        step.setStepNumber(100);
        return new Run(job, stepRepository.save(step).getId());
    }

    private void executorSendsTheFinalPlan(Run run, String changes) {
        String stepId = run.stepId().toString();
        String body = "{\"revision\":" + (++revision) + ",\"set\":{"
                + "\"planStructuredOutput/" + stepId + "\":" + changes + ","
                + "\"jobDiagnostics/" + stepId + "\":[],"
                + "\"structuredOutputStatus\":{\"state\":\"PERSISTED\",\"stepId\":\"" + stepId
                + "\",\"phase\":\"plan\",\"finalSnapshot\":true}}}";
        // The executor daemon writes the plan with the token of its job; the runner token of the step cannot
        String token = generateExecutorToken(run.job().getId());
        given()
                .headers("Authorization", "Bearer " + token, "Content-Type", "application/json")
                .body(body)
                .when()
                .post("/context/v1/" + run.job().getId() + "/patch")
                .then()
                .statusCode(HttpStatus.OK.value());
    }

    /** The run ends, as the scheduler ends it: the status is saved and the workspace's status is refreshed from it. */
    private void finishes(Run run, JobStatus status) {
        Job job = stored(run);
        job.setStatus(status);
        jobRepository.saveAndFlush(job);
        workspaceJobStatusService.refresh(job);
    }

    private Workspace workspace() {
        return workspaceRepository.findById(UUID.fromString(WORKSPACE_ID)).orElseThrow();
    }

    private Job stored(Run run) {
        return jobRepository.findById(run.job().getId()).orElseThrow();
    }

    private static final String ONE_CHANGE = "[{\"address\":\"aws_a.x\",\"action\":\"update\"}]";
    private static final String NO_CHANGE = "[]";

    @Test
    void thePlanCountsAreRecordedOnTheJobForAnyRun() {
        Run run = run(JobVia.UI.getValue(), planAndApply);

        executorSendsTheFinalPlan(run, "[{\"address\":\"a\",\"action\":\"create\"},{\"address\":\"b\",\"action\":\"replace\"},"
                + "{\"address\":\"c\",\"action\":\"update\"}]");

        assertThat(stored(run).getPlanAdd()).isEqualTo(2);
        assertThat(stored(run).getPlanChange()).isEqualTo(1);
        assertThat(stored(run).getPlanDestroy()).isEqualTo(1);
        // A run of this kind says nothing about drift.
        assertThat(stored(run).getDriftResult()).isNull();
        assertThat(workspace().getDriftStatus()).isNull();
    }

    @Test
    void aScheduledPlanOnlyRunWithChangesMakesTheWorkspaceDrifted() {
        Run run = run(JobVia.SCHEDULE.getValue(), planOnly);

        executorSendsTheFinalPlan(run, ONE_CHANGE);
        // The plan alone is not a result: the run can still fail.
        assertThat(workspace().getDriftStatus()).isNull();
        finishes(run, JobStatus.completed);

        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
        assertThat(workspace().getDriftJobId()).isEqualTo(run.job().getId());
        assertThat(workspace().getDriftFirstSeen()).isNotNull();
        assertThat(stored(run).getDriftResult()).isEqualTo("drift");
    }

    @Test
    void aLaterCheckWithNoChangesMakesItCleanAgain() {
        Run first = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(first, ONE_CHANGE);
        finishes(first, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");

        Run second = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(second, NO_CHANGE);
        finishes(second, JobStatus.noChanges);

        assertThat(workspace().getDriftStatus()).isEqualTo("clean");
        assertThat(workspace().getDriftFirstSeen()).isNull();
    }

    @Test
    void anOlderCheckArrivingLateDoesNotReplaceANewerResult() {
        Run older = run(JobVia.SCHEDULE.getValue(), planOnly);
        Run newer = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(newer, ONE_CHANGE);
        finishes(newer, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");

        executorSendsTheFinalPlan(older, NO_CHANGE);
        finishes(older, JobStatus.noChanges);

        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
        assertThat(workspace().getDriftJobId()).isEqualTo(newer.job().getId());
        // The older run still keeps its own result.
        assertThat(stored(older).getDriftResult()).isEqualTo("clean");
    }

    @Test
    void aRefreshOnlyPlanIsNotACheckBecauseItListsNoResourceChanges() {
        Run run = run(JobVia.SCHEDULE.getValue(), planOnly);
        Job refreshOnly = stored(run);
        refreshOnly.setRefreshOnly(true);
        jobRepository.save(refreshOnly);

        executorSendsTheFinalPlan(run, NO_CHANGE);
        finishes(run, JobStatus.noChanges);

        assertThat(workspace().getDriftStatus()).isNull();
        assertThat(stored(run).getDriftResult()).isNull();
    }

    @Test
    void recordingACheckDoesNotRewriteTheRestOfTheJobOrTheWorkspace() {
        Run run = run(JobVia.SCHEDULE.getValue(), planOnly);
        java.util.Date workspaceBefore = workspace().getUpdatedDate();
        java.util.Date jobBefore = stored(run).getUpdatedDate();

        executorSendsTheFinalPlan(run, ONE_CHANGE);
        jdbcTemplate.update("update job set status = 'completed' where id = ?", run.job().getId());
        driftCheckService.record(run.job().getId());

        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
        // A flush of the whole row would have audited an update and moved these.
        assertThat(workspace().getUpdatedDate()).isEqualTo(workspaceBefore);
        assertThat(stored(run).getUpdatedDate()).isEqualTo(jobBefore);
    }

    @Test
    void aPlanThatCanBeAppliedOrANonScheduledRunIsNotACheck() {
        Run canApply = run(JobVia.SCHEDULE.getValue(), planAndApply);
        executorSendsTheFinalPlan(canApply, ONE_CHANGE);
        finishes(canApply, JobStatus.completed);
        Run byHand = run(JobVia.UI.getValue(), planOnly);
        executorSendsTheFinalPlan(byHand, ONE_CHANGE);
        finishes(byHand, JobStatus.completed);

        assertThat(workspace().getDriftStatus()).isNull();
    }

    @Test
    void aRetriedWriteOfTheSamePlanChangesNothing() {
        Run run = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(run, ONE_CHANGE);
        finishes(run, JobStatus.completed);
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(workspace().getDriftStatus()).isEqualTo("drifted"));
        java.util.Date checked = workspace().getDriftLastChecked();

        // The scheduler looks at a finished run again every tick. The result is recorded once.
        finishes(run, JobStatus.completed);
        finishes(run, JobStatus.completed);

        assertThat(workspace().getDriftLastChecked()).isEqualTo(checked);
    }

    @Test
    void aScheduledPlanOfADestroyIsNotACheckAndLeavesACleanWorkspaceClean() {
        Run clean = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(clean, NO_CHANGE);
        finishes(clean, JobStatus.noChanges);
        assertThat(workspace().getDriftStatus()).isEqualTo("clean");

        Run destroy = run(JobVia.SCHEDULE.getValue(), planDestroy);
        executorSendsTheFinalPlan(destroy, "[{\"address\":\"a\",\"action\":\"delete\"},{\"address\":\"b\",\"action\":\"delete\"}]");
        finishes(destroy, JobStatus.completed);

        assertThat(workspace().getDriftStatus()).isEqualTo("clean");
        assertThat(workspace().getDriftJobId()).isEqualTo(clean.job().getId());
        assertThat(stored(destroy).getDriftResult()).isNull();
    }

    @Test
    void aCheckThatFailedAfterStreamingAPlanLeavesADriftedWorkspaceDrifted() {
        Run drifted = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(drifted, ONE_CHANGE);
        finishes(drifted, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");

        // The stream broke before any change was sent, so the final snapshot is empty, and then the run fails.
        Run failed = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(failed, NO_CHANGE);
        finishes(failed, JobStatus.failed);

        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
        assertThat(workspace().getDriftJobId()).isEqualTo(drifted.job().getId());
        assertThat(stored(failed).getDriftResult()).isNull();
    }

    @Test
    void aWorkspaceSavedAfterACheckWasRecordedKeepsTheResult() {
        Workspace loadedByTheScheduler = workspace();

        Run run = run(JobVia.SCHEDULE.getValue(), planOnly);
        executorSendsTheFinalPlan(run, ONE_CHANGE);
        finishes(run, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");

        loadedByTheScheduler.setLastJobStatus(JobStatus.completed);
        workspaceRepository.saveAndFlush(loadedByTheScheduler);

        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
        assertThat(workspace().getDriftJobId()).isEqualTo(run.job().getId());
        assertThat(workspace().getDriftFirstSeen()).isNotNull();
    }

    @Test
    void refreshingAFailedDriftJobTwiceIncrementsFailureCountOnlyOnce() {
        Run failedDrift = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);

        finishes(failedDrift, JobStatus.failed);
        finishes(failedDrift, JobStatus.failed);

        assertThat(workspace().getDriftConsecutiveFailures()).isEqualTo(1);
        assertThat(workspace().isDriftAutoPaused()).isFalse();
        assertThat(stored(failedDrift).getDriftResult()).isEqualTo("failed");
    }

    @Test
    void fiveFailedDriftChecksAutoPauseAndASuccessfulCheckResetsCounters() {
        for (int i = 1; i <= 5; i++) {
            Run failedDrift = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
            finishes(failedDrift, JobStatus.failed);
        }

        assertThat(workspace().getDriftConsecutiveFailures()).isEqualTo(5);
        assertThat(workspace().isDriftAutoPaused()).isTrue();

        Run recovery = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        executorSendsTheFinalPlan(recovery, NO_CHANGE);
        finishes(recovery, JobStatus.noChanges);

        assertThat(workspace().getDriftConsecutiveFailures()).isZero();
        assertThat(workspace().isDriftAutoPaused()).isFalse();
        assertThat(workspace().getDriftStatus()).isEqualTo("clean");
    }

    @Test
    void failedRemediationApplyAndStaleFailureDoNotIncrementDriftFailures() {
        Run newerSuccess = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        executorSendsTheFinalPlan(newerSuccess, NO_CHANGE);
        finishes(newerSuccess, JobStatus.noChanges);
        assertThat(workspace().getDriftConsecutiveFailures()).isZero();

        Run staleFailedPlan = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        // Simulate an older run ID compared to driftJobId
        jdbcTemplate.update("update workspace set drift_job_id = ? where id = ?", staleFailedPlan.job().getId() + 50, WORKSPACE_ID);
        finishes(staleFailedPlan, JobStatus.failed);
        assertThat(workspace().getDriftConsecutiveFailures()).isZero();

        Run failedApply = run(JobVia.WORKSPACE_DRIFT.getValue(), planAndApply);
        finishes(failedApply, JobStatus.failed);
        assertThat(workspace().getDriftConsecutiveFailures()).isZero();
    }

    @Test
    void spoolRecoveryBackfillsCountsWithoutResettingNewerFailuresOrAutoPause() {
        Run fallbackCheck = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        fallbackCheck.job().setPlanChanges(true);
        jobRepository.saveAndFlush(fallbackCheck.job());
        finishes(fallbackCheck, JobStatus.completed);

        assertThat(workspace().getDriftJobId()).isEqualTo(fallbackCheck.job().getId());
        assertThat(workspace().getDriftAdd()).isNull();

        // Five later drift checks fail and auto-pause the workspace
        for (int i = 1; i <= 5; i++) {
            Run failedDrift = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
            finishes(failedDrift, JobStatus.failed);
        }
        assertThat(workspace().getDriftConsecutiveFailures()).isEqualTo(5);
        assertThat(workspace().isDriftAutoPaused()).isTrue();

        // Late spool recovery delivers plan counts for the earlier fallback job
        executorSendsTheFinalPlan(fallbackCheck, ONE_CHANGE);
        driftCheckService.record(fallbackCheck.job().getId());

        Workspace reloaded = workspace();
        assertThat(reloaded.getDriftAdd()).isEqualTo(0);
        assertThat(reloaded.getDriftChange()).isEqualTo(1);
        assertThat(reloaded.getDriftDestroy()).isEqualTo(0);
        assertThat(reloaded.getDriftConsecutiveFailures()).isEqualTo(5);
        assertThat(reloaded.isDriftAutoPaused()).isTrue();
    }

    @Test
    void externalUserCannotCreateAJobWithReservedWorkspaceDriftVia() {
        io.terrakube.api.rs.team.Team team = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7")).orElseThrow();
        boolean prevPlan = team.isPlanJob();
        String prevRole = team.getRole();
        team.setPlanJob(true);
        team.setRole("plan");
        teamRepository.save(team);
        try {
            String payload = "{\"data\":{\"type\":\"job\",\"attributes\":{\"templateReference\":\""
                    + planOnly.getId() + "\",\"via\":\"WorkspaceDrift\"},\"relationships\":{\"workspace\":{\"data\":{\"type\":\"workspace\",\"id\":\""
                    + WORKSPACE_ID + "\"}}}}}";
            int status = given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                            "Content-Type", "application/vnd.api+json")
                    .body(payload)
                    .when()
                    .post("/api/v1/organization/" + ORGANIZATION_ID + "/job")
                    .then()
                    .extract().statusCode();

            assertThat(status).isEqualTo(HttpStatus.FORBIDDEN.value());
        } finally {
            team.setPlanJob(prevPlan);
            team.setRole(prevRole);
            teamRepository.save(team);
        }
    }

    @Test
    void autoRemediationCreatesQuartzJobContextWhenDispatchedFromAfterCommit() throws Exception {
        // Inspect the queued context before Quartz can consume its immediate trigger.
        pauseScheduler();
        // The dispatcher skips workspaces with active jobs, including jobs left by other test classes.
        Workspace ws = new Workspace();
        ws.setName("drift-remediation-" + UUID.randomUUID());
        ws.setSource("https://github.com/acme/repo.git");
        ws.setBranch("main");
        ws.setTerraformVersion("1.9.0");
        ws.setExecutionMode(ExecutionMode.remote);
        ws.setInheritExecutionMode(false);
        ws.setOrganization(organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow());
        ws.setDriftDetectionEnabled(true);
        ws.setDriftAutoRemediate(true);
        ws.setDefaultTemplate(planAndApply.getId().toString());
        ws = workspaceRepository.saveAndFlush(ws);
        Run driftRun = null;
        Integer remediationJobId = null;
        try {
            driftRun = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly, ws);
            executorSendsTheFinalPlan(driftRun, ONE_CHANGE);
            finishes(driftRun, JobStatus.completed);

            Job remediation = jobRepository
                    .findFirstByWorkspaceAndViaAndTriggeredByJobIdIsNotNullOrderByIdDesc(
                            ws, JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue())
                    .orElse(null);
            assertThat(remediation).isNotNull();
            assertThat(remediation.getTriggeredByJobId()).isEqualTo(driftRun.job().getId());
            remediationJobId = remediation.getId();

            JobKey jobKey = new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + remediationJobId);
            assertThat(scheduler.checkExists(jobKey)).isTrue();
        } finally {
            if (remediationJobId != null) {
                scheduler.deleteJob(new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + remediationJobId));
                jdbcTemplate.update("delete from job where id = ?", remediationJobId);
            }
            if (driftRun != null) {
                stepRepository.deleteById(driftRun.stepId());
                jobRepository.deleteById(driftRun.job().getId());
            }
            workspaceRepository.deleteById(ws.getId());
        }
    }

    private Workspace newNightlyWorkspace(Organization organization) {
        Workspace ws = new Workspace();
        ws.setName("nightly-batch-test-" + UUID.randomUUID());
        ws.setSource("https://github.com/acme/repo.git");
        ws.setBranch("main");
        ws.setExecutionMode(ExecutionMode.remote);
        ws.setInheritExecutionMode(false);
        ws.setTerraformVersion("1.9.0");
        ws.setOrganization(organization);
        ws.setDriftDetectionEnabled(true);
        ws.setDriftScheduleMode(DriftScheduleMode.NIGHTLY_BATCH);
        ws.setDriftTimezone("UTC");
        ws.setDriftAutoPaused(false);
        ws.setLocked(false);
        ws.setLastJobStatus(JobStatus.completed);
        return workspaceRepository.saveAndFlush(ws);
    }

    @Test
    void concurrentChecksRespectTheGlobalLimit(@Autowired WorkspaceDriftJobWriter writer,
            @org.springframework.beans.factory.annotation.Value("${io.terrakube.workspace.drift.maxActiveJobs:5}") int limit)
            throws Exception {
        pauseScheduler();
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        List<Workspace> candidates = new ArrayList<>();
        List<JobStatus> active = List.of(JobStatus.pending, JobStatus.queue, JobStatus.running);
        long initial = jobRepository.countByViaAndStatusIn(JobVia.WORKSPACE_DRIFT.getValue(), active);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(6)) {
            for (int i = 0; i < 6; i++) {
                candidates.add(newNightlyWorkspace(organization));
            }
            var attempts = candidates.stream().map(ws -> pool.submit(() -> {
                start.await();
                return writer.persistDriftCheckJob(ws, "serviceAccount").isPresent();
            })).toList();
            start.countDown();
            int admitted = 0;
            for (var attempt : attempts) {
                if (attempt.get(30, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            long available = limit <= 0 ? candidates.size() : Math.max(0, limit - initial);
            assertThat(admitted).isEqualTo((int) Math.min(available, candidates.size()));
        } finally {
            for (Workspace ws : candidates) {
                jdbcTemplate.update("delete from job where workspace_id = ?", ws.getId().toString());
                workspaceRepository.deleteById(ws.getId());
            }
        }
    }

    @Test
    void nightlyEvaluationJobDispatchesAllBatchesAgainstRealDatabaseWithoutSkipping() throws Exception {
        pauseScheduler();
        Organization organization = organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
        List<UUID> createdWorkspaceIds = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                createdWorkspaceIds.add(newNightlyWorkspace(organization).getId());
            }

            // batchSize = 2 across 3 workspaces forces the scan to advance its cursor.
            WorkspaceDriftEvaluationJob evalJob = new WorkspaceDriftEvaluationJob(
                    workspaceRepository, jobRepository, workspaceDriftDispatchService, 2, 100, 50, 2, 12);
            evalJob.execute(Mockito.mock(JobExecutionContext.class));

            for (UUID wsId : createdWorkspaceIds) {
                Workspace ws = workspaceRepository.findById(wsId).orElseThrow();
                Job queued = jobRepository.findFirstByWorkspaceOrderByIdDesc(ws).orElse(null);
                assertThat(queued).isNotNull();
                assertThat(queued.getVia()).isEqualTo(JobVia.WORKSPACE_DRIFT.getValue());
                scheduler.deleteJob(new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + queued.getId()));
                jdbcTemplate.update("delete from job where id = ?", queued.getId());
            }
        } finally {
            for (UUID wsId : createdWorkspaceIds) {
                jdbcTemplate.update("delete from job where workspace_id = ?", wsId.toString());
                jdbcTemplate.update("delete from workspace where id = ?", wsId.toString());
            }
        }
    }

    private void reconcile(Run run, JobStatus outcome) {
        Step step = stepRepository.findById(run.stepId()).orElseThrow();
        step.setStatus(outcome);
        stepRepository.saveAndFlush(step);
        reconciliation.reconcile(run.job().getId(), false);
    }

    @Test
    void reconciliationRecordsTheCommittedOutcomeAndClearsDriftAfterRemediation() {
        Run check = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        executorSendsTheFinalPlan(check, ONE_CHANGE);
        reconcile(check, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("drifted");

        Run failed = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        reconcile(failed, JobStatus.failed);
        assertThat(workspace().getDriftConsecutiveFailures()).isEqualTo(1);

        Run remedy = run(JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue(), planAndApply);
        reconcile(remedy, JobStatus.completed);
        assertThat(workspace().getDriftStatus()).isEqualTo("clean");
        assertThat(jobRepository.findById(remedy.job().getId()).orElseThrow().getDriftResult()).isEqualTo("clean");
    }

    @Test
    void invalidTriggerRequestsAreRejectedBeforeDatabaseConstraints() {
        Workspace ws = workspace();
        var config = new io.terrakube.api.rs.notification.NotificationConfiguration();
        config.setName("trigger-validation-" + UUID.randomUUID());
        config.setChannelType(io.terrakube.api.rs.notification.NotificationChannelType.WEBHOOK);
        config.setDestinationUrl("https://hooks.example.invalid/drift");
        config.setWorkspace(ws);
        config.setOrganization(ws.getOrganization());
        notificationConfigurationRepository.saveAndFlush(config);
        var trigger = new io.terrakube.api.rs.notification.NotificationTrigger();
        trigger.setConfiguration(config);
        trigger.setJobStatus(JobStatus.completed);
        notificationTriggerRepository.saveAndFlush(trigger);
        try {
            String path = "/api/v1/notification_configuration/" + config.getId() + "/triggers";
            String auth = "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS");
            for (String event : List.of("null", "\"DRIFT_DETECTED\"")) {
                String attributes = "\"attributes\":{\"eventType\":" + event + ",\"jobStatus\":\"completed\"}";
                given().headers("Authorization", auth, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"notification_trigger\"," + attributes + "}}")
                        .post(path).then().statusCode(400);
                given().headers("Authorization", auth, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"notification_trigger\",\"id\":\"" + trigger.getId() + "\"," + attributes + "}}")
                        .patch(path + "/" + trigger.getId()).then().statusCode(400);
            }
        } finally {
            notificationTriggerRepository.delete(trigger);
            notificationConfigurationRepository.delete(config);
        }
    }

    @Test
    void stalePersistenceContextKeepsTheFirstJobsTimestamp() {
        Run first = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        Run second = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        executorSendsTheFinalPlan(first, ONE_CHANGE);
        executorSendsTheFinalPlan(second, ONE_CHANGE);
        jdbcTemplate.update("update job set status = 'completed' where id in (?, ?)",
                first.job().getId(), second.job().getId());
        transactions.executeWithoutResult(status -> {
            // Hold the second reader's stale snapshot while the first writer commits independently.
            assertThat(workspace().getDriftStatus()).isNull();
            driftCheckService.record(first.job().getId());
            assertThat(workspace().getDriftStatus()).isNull();
            // Reuse this transaction instead of starting another REQUIRES_NEW persistence context.
            DriftCheckService target = AopTestUtils.getTargetObject(driftCheckService);
            target.record(second.job().getId());
        });
        assertThat(workspace().getDriftJobId()).isEqualTo(second.job().getId());
        assertThat(workspace().getDriftFirstSeen()).isEqualTo(
                jobRepository.findById(first.job().getId()).orElseThrow().getCreatedDate());
    }

    private NotificationTrigger createDriftTrigger() {
        Workspace ws = workspaceRepository.findById(UUID.fromString(WORKSPACE_ID)).orElseThrow();
        NotificationConfiguration config = new NotificationConfiguration();
        config.setName("drift-race-" + UUID.randomUUID());
        config.setChannelType(io.terrakube.api.rs.notification.NotificationChannelType.WEBHOOK);
        config.setDestinationUrl("https://hooks.example.invalid/drift");
        config.setWorkspace(ws);
        config.setOrganization(ws.getOrganization());
        config.setActive(true);
        config = notificationConfigurationRepository.saveAndFlush(config);

        NotificationTrigger trigger = new NotificationTrigger();
        trigger.setConfiguration(config);
        trigger.setEventType(io.terrakube.api.rs.notification.NotificationEventType.DRIFT_DETECTED);
        trigger.setJobStatus(null);
        return notificationTriggerRepository.saveAndFlush(trigger);
    }

    @Test
    void rolledBackNotificationRetriesTheWholeRecordingExactlyOnce() throws Exception {
        pauseScheduler();
        NotificationTrigger trigger = createDriftTrigger();
        Run check = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        int jobId = check.job().getId();
        try {
            executorSendsTheFinalPlan(check, ONE_CHANGE);
            doAnswer(invocation -> {
                invocation.callRealMethod();
                throw new IllegalStateException("simulated outbox failure");
            }).doCallRealMethod().when(driftNotifications).notifyDriftDetected(any(), any(), any());

            reconcile(check, JobStatus.completed);
            assertThat(stored(check).getStatus()).isEqualTo(JobStatus.completed);
            assertThat(stored(check).getDriftResult()).isNull();
            assertThat(workspace().getDriftStatus()).isNull();
            assertThat(outboxRows(jobId)).isZero();
            assertThat(retryRows(jobId)).isOne();

            driftRecording.retryPending(10);
            driftRecording.retryPending(10);
            assertThat(stored(check).getDriftResult()).isEqualTo("drift");
            assertThat(workspace().getDriftStatus()).isEqualTo("drifted");
            assertThat(outboxRows(jobId)).isOne();
            assertThat(retryRows(jobId)).isZero();
        } finally {
            jdbcTemplate.update("delete from drift_record_retry where job_id = ?", jobId);
            jdbcTemplate.update("delete from notification_outbox where job_id = ?", jobId);
            notificationTriggerRepository.delete(trigger);
            notificationConfigurationRepository.delete(trigger.getConfiguration());
        }
    }

    private Integer outboxRows(int jobId) {
        return jdbcTemplate.queryForObject(
                "select count(*) from notification_outbox where job_id = ? and event_type = 'DRIFT_DETECTED'",
                Integer.class, jobId);
    }

    private Integer retryRows(int jobId) {
        return jdbcTemplate.queryForObject("select count(*) from drift_record_retry where job_id = ?", Integer.class, jobId);
    }

    @Test
    void twoConcurrentDriftJobsOnSameWorkspaceEnqueueSingleOutboxRowAndKeepFirstSeen() throws Exception {
        NotificationTrigger trigger = createDriftTrigger();
        NotificationConfiguration config = trigger.getConfiguration();

        Run firstRun = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        Run secondRun = run(JobVia.WORKSPACE_DRIFT.getValue(), planOnly);
        executorSendsTheFinalPlan(firstRun, ONE_CHANGE);
        executorSendsTheFinalPlan(secondRun, ONE_CHANGE);
        jdbcTemplate.update("update job set status = 'completed' where id in (?, ?)",
                firstRun.job().getId(), secondRun.job().getId());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Callable<Void> taskFirst = () -> {
                ready.countDown();
                go.await();
                driftCheckService.record(firstRun.job().getId());
                return null;
            };
            Callable<Void> taskSecond = () -> {
                ready.countDown();
                go.await();
                driftCheckService.record(secondRun.job().getId());
                return null;
            };
            Future<Void> f1 = pool.submit(taskFirst);
            Future<Void> f2 = pool.submit(taskSecond);
            ready.await();
            go.countDown();
            f1.get();
            f2.get();

            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from notification_outbox where job_id in (?, ?) and event_type = 'DRIFT_DETECTED'",
                    Integer.class,
                    firstRun.job().getId(),
                    secondRun.job().getId());
            assertThat(count).isEqualTo(1);
            assertThat(workspace().getDriftFirstSeen()).isNotNull();
        } finally {
            jdbcTemplate.update("delete from notification_outbox where job_id in (?, ?)",
                    firstRun.job().getId(), secondRun.job().getId());
            notificationTriggerRepository.delete(trigger);
            notificationConfigurationRepository.delete(config);
        }
    }
}
