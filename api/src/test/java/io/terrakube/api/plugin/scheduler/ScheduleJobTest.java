package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException;
import org.springframework.dao.DataIntegrityViolationException;
import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.Collections;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService.HookState;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.DispatchNotClaimedException;
import io.terrakube.api.rs.agent.Agent;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.commons.lang3.time.DateUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quartz.JobDataMap;
import org.quartz.JobKey;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.Scheduler;

import graphql.Assert;
import io.terrakube.api.helpers.FailUnkownMethod;
import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryCalculator;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryMetrics;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.DispatchRetryableException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral.EphemeralExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Command;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.scheduler.job.tcl.model.ScheduleTemplate;
import io.terrakube.api.plugin.scheduler.inactive.InactiveJobsProperties;
import io.terrakube.api.plugin.softdelete.SoftDeleteService;
import io.terrakube.api.plugin.variable.IncompleteVariableException;
import io.terrakube.api.plugin.variable.InvalidVariableCategoryException;
import io.terrakube.api.plugin.variable.WorkspaceVariableValidationService;
import io.terrakube.api.plugin.vcs.PrCommentService;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.ScheduleRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import io.terrakube.api.rs.workspace.schedule.Schedule;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(MockitoExtension.class)
public class ScheduleJobTest {
    @Mock
    private JobOutcomeMetrics outcomes;

    JobRepository jobRepository;
    StepRepository stepRepository;
    TclService tclService;
    ExecutorService executorService;
    WorkspaceRepository workspaceRepository;
    SoftDeleteService softDeleteService;
    ScheduleJobService scheduleJobService;
    GitHubWebhookService gitHubWebhookService;
    PrCommentService prCommentService;
    ScheduleRepository scheduleRepository;
    TemplateRepository templateRepository;
    EphemeralExecutorService ephemeralExecutorService;
    GitLabWebhookService gitLabWebhookService;
    GlobalVarRepository globalVarRepository;
    VariableRepository variableRepository;
    WorkspaceVariableValidationService workspaceVariableValidationService;
    PolicyApprovalGuard policyApprovalGuard;
    RedisTemplate<String, Object> redisTemplate;
    ValueOperations<String, Object> valueOperations;
    JobNotificationTrigger jobNotificationTrigger;
    io.terrakube.api.plugin.scheduler.reconciliation.JobReconciliationService jobReconciliationService;
    io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties reconciliationProperties;
    DispatchRetryProperties dispatchRetryProperties;
    DispatchRetryCalculator dispatchRetryCalculator;
    DispatchRetryMetrics dispatchRetryMetrics;
    InactiveJobsProperties inactiveJobsProperties = new InactiveJobsProperties();
    JobStatusChangeService jobStatusChangeService = mock(JobStatusChangeService.class);

    UUID stepId = UUID.randomUUID();

    @BeforeEach
    public void setup() {
        jobRepository = mock(JobRepository.class, new FailUnkownMethod<JobRepository>());
        stepRepository = mock(StepRepository.class, new FailUnkownMethod<StepRepository>());
        tclService = mock(TclService.class, new FailUnkownMethod<TclService>());
        executorService = mock(ExecutorService.class, new FailUnkownMethod<ExecutorService>());
        workspaceRepository = mock(WorkspaceRepository.class, new FailUnkownMethod<WorkspaceRepository>());
        softDeleteService = mock(SoftDeleteService.class, new FailUnkownMethod<SoftDeleteService>());
        scheduleJobService = mock(ScheduleJobService.class, new FailUnkownMethod<ScheduleJobService>());
        gitHubWebhookService = mock(GitHubWebhookService.class, new FailUnkownMethod<GitHubWebhookService>());
        prCommentService = mock(PrCommentService.class, new FailUnkownMethod<PrCommentService>());
        scheduleRepository = mock(ScheduleRepository.class, new FailUnkownMethod<ScheduleRepository>());
        templateRepository = mock(TemplateRepository.class, new FailUnkownMethod<TemplateRepository>());
        gitLabWebhookService = mock(GitLabWebhookService.class, new FailUnkownMethod<GitLabWebhookService>());
        globalVarRepository = mock(GlobalVarRepository.class, new FailUnkownMethod<GlobalVarRepository>());
        variableRepository = mock(VariableRepository.class, new FailUnkownMethod<VariableRepository>());
        workspaceVariableValidationService = mock(
                WorkspaceVariableValidationService.class,
                new FailUnkownMethod<WorkspaceVariableValidationService>());
        lenient().doNothing().when(workspaceVariableValidationService).validateWorkspaceVariables(any());
        policyApprovalGuard = mock(PolicyApprovalGuard.class);
        lenient().doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(any(), anyInt(), any());
        lenient().doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceOrderByIdDesc(any());
        lenient().doReturn(Optional.empty()).when(prCommentService).extractRunSummary(any());
        lenient().doNothing().when(prCommentService).postPlanAwaitingApproval(any());

        redisTemplate = mock(RedisTemplate.class, new FailUnkownMethod<RedisTemplate>());
        valueOperations = mock(ValueOperations.class, new FailUnkownMethod<ValueOperations>());
        // Plain mock (not FailUnkownMethod): almost every status-transition path under test now
        // calls notifyStatusChanged(), and its outcome is irrelevant to what these tests assert.
        jobNotificationTrigger = mock(JobNotificationTrigger.class);
        lenient().doReturn(valueOperations).when(redisTemplate).opsForValue();
        lenient().doReturn(true).when(valueOperations).setIfAbsent(any(), any(), any(Duration.class));
        lenient().doReturn(true).when(redisTemplate).delete(anyString());
        // Lock release, renewal and dispatch claims run as Lua scripts; 1 = this worker owns the lock.
        lenient().doReturn(1L).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));

        // Default to "next in line, no one to wake" so non-FIFO tests behave as before; the
        // ordering tests below override these.
        lenient().doReturn(true).when(jobRepository).isJobNextInDispatchOrder(anyInt(), anyBoolean());
        // A dispatched job is still pending or approved with a pending step unless a test says otherwise.
        lenient().doReturn(1).when(jobRepository).markDispatched(anyInt(), any(), any());
        lenient().doReturn(1).when(jobRepository).failDispatched(anyInt(), any(), any());
        lenient().doReturn(Optional.empty()).when(jobRepository).findById(anyInt());
        lenient().doReturn(Optional.empty()).when(stepRepository).findById(any());
        lenient().doNothing().when(scheduleJobService).wakeQueueHead();
        lenient().doNothing().when(scheduleJobService).onDispatched(anyInt());
        lenient().doNothing().when(scheduleJobService).onExecutorUnavailable(anyInt(), anyBoolean());
        lenient().doNothing().when(scheduleJobService).onQueueHeadWakeStarted(anyInt());

        jobReconciliationService = mock(
                io.terrakube.api.plugin.scheduler.reconciliation.JobReconciliationService.class,
                new FailUnkownMethod<>());
        // Guard off by default so the existing dispatch-order tests keep exercising the original
        // queries; a dedicated test flips it on. Behaviour is identical either way (same rows).
        reconciliationProperties = new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties();
        reconciliationProperties.setAdmissionGuardEnabled(false);

        // Real (not mocked) properties/calculator: deterministic pure logic, so asserting on the
        // resulting Job fields is more direct than stubbing a mock calculator. Plain mock (not
        // FailUnkownMethod) for metrics since most tests don't care about every counter call.
        dispatchRetryProperties = new DispatchRetryProperties();
        // Deferral guard off by default so the existing admission-guard-flag tests keep
        // exercising isJobNextInDispatchOrderExecutable/findNextDispatchableExecutableJobId
        // unchanged; no current test here needs the deferral-aware FIFO ladder itself (that's
        // covered by JobDispatchOrderRepositoryIntegrationTest / ExecutorAvailabilityListenerTest
        // / SchedulerQueueMetricsTest) - these tests are about the backoff bookkeeping only.
        dispatchRetryProperties.setAdmissionDeferralEnabled(false);
        dispatchRetryCalculator = new DispatchRetryCalculator(dispatchRetryProperties);
        dispatchRetryMetrics = mock(DispatchRetryMetrics.class);
    }

    private void verifyLockReleasedOnce(Job job) {
        verify(redisTemplate, times(1)).execute(any(RedisScript.class),
                eq(List.of(ExecutionLease.lockKey(job.getId()))), any(Object[].class));
    }

    private ScheduleJob subject() {
        return new ScheduleJob(
                scheduleRepository,
                templateRepository,
                gitLabWebhookService,
                jobRepository, outcomes,
                stepRepository,
                tclService,
                executorService,
                workspaceRepository,
                softDeleteService,
                scheduleJobService,
                redisTemplate,
                gitHubWebhookService,
                null,
                prCommentService,
                globalVarRepository,
                variableRepository,
                workspaceVariableValidationService,
                policyApprovalGuard,
                jobNotificationTrigger,
                new WorkspaceJobStatusService(jobRepository, workspaceRepository),
                jobReconciliationService,
                reconciliationProperties,
                dispatchRetryProperties,
                dispatchRetryCalculator,
                dispatchRetryMetrics,
                inactiveJobsProperties,
                jobStatusChangeService,
                new org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler(), null);
    }

    private Job job(JobStatus status) {
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITLAB);

        Organization org = new Organization();
        org.setName("ze-org");

        Workspace workspace = new Workspace();
        workspace.setLocked(false);
        workspace.setVcs(vcs);

        Step step = new Step();
        step.setId(stepId);
        step.setStatus(JobStatus.pending);

        Job job = new Job();
        job.setId(4711);
        job.setStatus(status);
        job.setCreatedDate(new Date(System.currentTimeMillis()));
        job.setVia("GitLab");
        job.setOrganization(org);
        job.setWorkspace(workspace);
        job.setPlanChanges(true);
        job.setStep(Collections.singletonList(step));

        return job;
    }

    @Test
    public void expiredJobsAreDescheduled() {
        Job job = job(JobStatus.pending);
        job.setCreatedDate(DateUtils.addDays(new Date(System.currentTimeMillis()), -1));

        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceAndIdLessThanOrderByUpdatedDateDesc(any(), anyInt());
        doReturn(job).when(jobRepository).save(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.failed, null);
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
    }

    @Test
    public void expiredJobsRunTheStatusChangeFollowUpAndRecordWhy() {
        Job job = job(JobStatus.pending);
        job.setCreatedDate(DateUtils.addDays(new Date(System.currentTimeMillis()), -1));

        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceAndIdLessThanOrderByUpdatedDateDesc(any(), anyInt());
        doReturn(job).when(jobRepository).save(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        verify(jobStatusChangeService, times(1)).afterStatusChanged(job);
        Assertions.assertTrue(job.getOutput().contains("Closed by Terrakube: The run did not finish within 6 hours"));
    }

    @Test
    public void aRunWaitingForApprovalIsNotClosedByTheSixHourLimit() {
        Job job = job(JobStatus.waitingApproval);
        job.setCreatedDate(DateUtils.addDays(new Date(System.currentTimeMillis()), -2));

        org.mockito.Mockito.lenient().doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        org.mockito.Mockito.lenient().doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        org.mockito.Mockito.lenient().doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());
        org.mockito.Mockito.lenient().doReturn(false).when(tclService).isTemplatePlanOnly(any());
        org.mockito.Mockito.lenient().doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        org.mockito.Mockito.lenient().doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        subject().runExecution(job);

        Assertions.assertEquals(JobStatus.waitingApproval, job.getStatus());
        verify(workspaceRepository).updateLastJobStatus(any(), eq(JobStatus.waitingApproval), any());
        verify(jobStatusChangeService, never()).publishStatus(any());
        verify(jobStatusChangeService, never()).afterStatusChanged(any());
    }

    @Test
    public void aRunWaitingBehindAnUnfinishedRunIsNotClosedByTheSixHourLimit() {
        Job job = job(JobStatus.pending);
        job.setCreatedDate(DateUtils.addDays(new Date(System.currentTimeMillis()), -2));
        Job inFront = job(JobStatus.waitingApproval);

        org.mockito.Mockito.lenient().doReturn(Optional.of(List.of(inFront)))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        org.mockito.Mockito.lenient().doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        org.mockito.Mockito.lenient().doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());
        org.mockito.Mockito.lenient().doReturn(false).when(tclService).isTemplatePlanOnly(any());
        org.mockito.Mockito.lenient().doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        org.mockito.Mockito.lenient().doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        subject().runExecution(job);

        Assertions.assertEquals(JobStatus.pending, job.getStatus());
        verify(jobStatusChangeService, never()).afterStatusChanged(any());
    }

    @Test
    public void expiredJobsAreDescheduledEvenIfVcsIntegrationFails() {
        Job job = job(JobStatus.pending);
        job.setCreatedDate(DateUtils.addDays(new Date(System.currentTimeMillis()), -1));

        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(Optional.empty()).when(jobRepository).findFirstByWorkspaceAndIdLessThanOrderByUpdatedDateDesc(any(), anyInt());
        doReturn(job).when(jobRepository).save(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doThrow(new RuntimeException("Boom!")).when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.failed, job.getStatus());
    }

    @Test
    public void pendingJobWithPlanChanges() throws Exception {
        Job job = job(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        verify(jobRepository, times(1)).markDispatched(eq(job.getId()), eq(stepId), any());
        verify(valueOperations, times(1)).setIfAbsent(any(), any(), any(Duration.class));
        verifyLockReleasedOnce(job);
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
        verify(jobNotificationTrigger, times(1)).notifyStatusChanged(job);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    public void jobCancelledWhileItIsBeingDispatchedStaysCancelled(boolean newInstance) throws Exception {
        Job job = job(JobStatus.pending);
        // The job row as the database holds it: the user's cancel lands while the executor is
        // still answering the dispatch, after the scheduler loaded its own copy of the job.
        AtomicReference<JobStatus> stored = new AtomicReference<>(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(newInstance ? job(JobStatus.pending) : job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doAnswer(invocation -> {
            stored.set(JobStatus.cancelled);
            return null;
        }).when(executorService).execute(any(), any(), any());
        lenient().doAnswer(invocation -> {
            stored.set(invocation.<Job>getArgument(0).getStatus());
            return invocation.getArgument(0);
        }).when(jobRepository).save(any());
        lenient().doAnswer(invocation -> {
            if (stored.get() != JobStatus.pending && stored.get() != JobStatus.approved) {
                return 0;
            }
            stored.set(JobStatus.queue);
            return 1;
        }).when(jobRepository).markDispatched(anyInt(), any(), any());
        lenient().doAnswer(invocation -> {
            Job current = job(stored.get());
            return Optional.of(current);
        }).when(jobRepository).findById(anyInt());
        lenient().doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        lenient().doReturn(null).when(stepRepository).save(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.cancelled, stored.get());
        Assertions.assertEquals(JobStatus.cancelled, job.getStatus());
        // Its steps are closed the way the scheduler closes the steps of any other cancelled job.
        Assertions.assertEquals(JobStatus.cancelled, job.getStep().get(0).getStatus());
        verify(jobNotificationTrigger, never()).notifyStatusChanged(any());
        verify(jobStatusChangeService, never()).publishStatus(any());
        verify(workspaceRepository).updateLastJobStatus(any(), eq(JobStatus.cancelled), any());
    }

    @Test
    public void pendingJobWithPolicyEvaluation() throws Exception {
        Job job = job(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.policyEvaluation.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        verify(jobRepository, times(1)).markDispatched(eq(job.getId()), eq(stepId), any());
        verify(valueOperations, times(1)).setIfAbsent(any(), any(), any(Duration.class));
        verifyLockReleasedOnce(job);
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
        verify(jobNotificationTrigger, times(1)).notifyStatusChanged(job);
    }

    @Test
    public void dispatchDiagnosticSaveFailureStillFailsStepsAndUpdatesVcs() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doThrow(new DataIntegrityViolationException("diagnostic write failed")).doReturn(null)
                .when(stepRepository).save(any());
        doThrow(new ExecutionException(new Exception("Boom!"))).when(executorService).execute(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        // Seems odd that we do not remove the job from the scheduler?
        Assert.assertTrue(subject().runExecution(job));

        verify(jobRepository, times(1)).failDispatched(eq(job.getId()), eq(stepId), any());
        verify(outcomes).afterWrite(job.getVia(), JobStatus.failed);
        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.unknown, null);
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
    }

    @Test
    public void pendingJobFailsSafelyWhenTheDispatchExceptionHasANullMessage() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doThrow(new ExecutionException((String) null, null)).when(executorService).execute(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        // Regression test: errorJobAtStep used to call e.getMessage() unconditionally, which
        // NPEs for an exception with no message instead of failing the job cleanly.
        Assert.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
        Assertions.assertEquals("Error sending to executor: Executor submission failed. See the Terrakube API log for details.", job.getStep().get(0).getName());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "Vault dynamic credentials: VAULT_ADDR is not set, Vault dynamic credentials: VAULT_ADDR is not set",
            "Vault response from https://internal.example, Could not prepare dynamic credentials."
    })
    public void dispatchFailureStoresOnlyClassifiedDiagnostics(String detail, String expectedDetail) throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doThrow(new ExecutionException("proxy response\0" + "x".repeat(4096), new DynamicCredentialsException(detail))).when(executorService).execute(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        String expected = "Error sending to executor: " + expectedDetail;
        Step failedStep = job.getStep().get(0);
        Assertions.assertEquals(expected, failedStep.getName());
        Assertions.assertEquals(expected, failedStep.getDispatchError());
    }

    @Test
    public void pendingJobFailsClearlyWithWorkspaceAndKeyWhenVariableHasNoCategory() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doThrow(new InvalidVariableCategoryException("LEGACY_VAR has no category"))
                .when(workspaceVariableValidationService).validateWorkspaceVariables(any());
        doReturn("Run blocked because this workspace has variables with no category (must be TERRAFORM or ENV).\n- LEGACY_VAR")
                .when(workspaceVariableValidationService).buildInvalidCategoryMessage(any(Workspace.class));
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(job.getStep().get(0)).when(stepRepository).getReferenceById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        // A malformed legacy variable must fail the job outright, not leave it pending/retrying.
        Assertions.assertTrue(subject().runExecution(job));

        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
        Assertions.assertEquals(WorkspaceVariableValidationService.INVALID_CATEGORY_STEP_NAME, job.getStep().get(0).getName());
        Assertions.assertTrue(job.getOutput().contains("LEGACY_VAR"));
    }

    @Test
    public void pendingJobFailsWhenWorkspaceVariablesAreIncomplete() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doThrow(new IncompleteVariableException("TF_API_TOKEN is incomplete"))
                .when(workspaceVariableValidationService).validateWorkspaceVariables(any());
        doReturn("Run blocked because this workspace still has incomplete sensitive variables.\n- TF_API_TOKEN")
                .when(workspaceVariableValidationService).buildIncompleteVariableMessage(any(Workspace.class));
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(job.getStep().get(0)).when(stepRepository).getReferenceById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(WorkspaceVariableValidationService.INCOMPLETE_VARIABLE_STEP_NAME, job.getStep().get(0).getName());
        Assertions.assertTrue(job.getOutput().contains("TF_API_TOKEN"));
    }

    @Test
    public void pendingJobRetriesWhenExecutorUnavailable() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doThrow(new ExecutorUnavailableException("no ready executor")).when(executorService).execute(any(), any(), any());

        // No free executor should leave the job in place for the next Quartz retry
        // (JOB_CONTEXT_INTERVAL), not fail it outright.
        Assert.assertFalse(subject().runExecution(job));
        // ...and tell the queue-head wake whether the executor answered (it did not here).
        verify(scheduleJobService, times(1)).onExecutorUnavailable(job.getId(), false);

        verify(jobRepository, times(0)).save(any());
        verify(stepRepository, times(0)).save(any());
        verify(gitLabWebhookService, times(0)).sendCommitStatus(any(), any(), any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void pendingJobIsRetriedNotFailedWhenTheWorkerCouldNotClaimTheDispatch() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());
        UUID stepId = job.getStep().get(0).getId();

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        // The lock expired while credentials were prepared, or another worker already claimed the step.
        doThrow(new io.terrakube.api.plugin.scheduler.job.tcl.executor.DispatchNotClaimedException("lock lost"))
                .when(executorService).execute(any(), any(), any());

        Assert.assertFalse(subject().runExecution(job));

        verify(jobRepository, times(0)).save(any());
        verify(stepRepository, times(0)).save(any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "GitHub rate-limited this request (429). Will retry.",
            "AWS KMS Sign failed (ThrottlingException; HTTP 400)"})
    public void pendingJobSchedulesRetryOnDispatchRetryableFailure(String error) throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doThrow(new DispatchRetryableException(error, null, null))
                .when(executorService).execute(any(), any(), any());

        // A transient/rate-limited pre-submission failure must not fail the job outright - it
        // should stay pending and keep its existing 30s trigger, with the attempt recorded.
        Assert.assertFalse(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.pending, job.getStatus());
        Assertions.assertEquals(1, job.getDispatchFailureCount());
        Assertions.assertNotNull(job.getDispatchFirstFailureAt());
        Assertions.assertNotNull(job.getDispatchNextRetryAt());
        Assertions.assertTrue(job.getDispatchNextRetryAt().after(new Date()));
        Assertions.assertEquals(error, job.getDispatchLastError());
        verify(gitLabWebhookService, times(0)).sendCommitStatus(any(), any(), any());
        verify(dispatchRetryMetrics).retryScheduled();
        verify(dispatchRetryMetrics, never()).budgetExhausted();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = JobStatus.class, names = {"pending", "approved"})
    void importFailureRetriesBeforeExecutorSubmission(JobStatus status) throws Exception {
        Job job = job(status);
        job.setPlanChanges(true);
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doThrow(new TclService.ImportTokenException(stepId.toString(), new OAuthUnavailableException(false)))
                .when(tclService).getNextFlow(job);
        Assert.assertFalse(subject().runExecution(job));
        Assertions.assertEquals(status, job.getStatus());
        Assertions.assertEquals(1, job.getDispatchFailureCount());
        Assertions.assertNotNull(job.getDispatchNextRetryAt());
        verify(executorService, never()).execute(any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void importReconnectOrExhaustionFailsTheStep(boolean reconnect) throws Exception {
        Job job = job(JobStatus.pending);
        if (!reconnect) job.setDispatchFailureCount(dispatchRetryProperties.getMaxAttempts() - 1);
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(job);
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(stepId);
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doThrow(new OAuthUnavailableException(true)).when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doThrow(new TclService.ImportTokenException(stepId.toString(), new OAuthUnavailableException(reconnect)))
                .when(tclService).getNextFlow(job);
        Assert.assertTrue(subject().runExecution(job));
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertTrue(job.getStep().get(0).getDispatchError().contains("VCS"));
        verify(executorService, never()).execute(any(), any(), any());
    }

    @Test
    public void pendingJobFailsWhenDispatchRetryBudgetExhausted() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        job.setDispatchFailureCount(dispatchRetryProperties.getMaxAttempts() - 1);
        job.setDispatchFirstFailureAt(new Date());

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doThrow(new DispatchRetryableException("GitHub rate-limited this request (429). Will retry.", null, null))
                .when(executorService).execute(any(), any(), any());

        // The Nth attempt (maxAttempts) must fail the job for good instead of retrying forever.
        Assert.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
        verify(dispatchRetryMetrics).budgetExhausted();
        verify(dispatchRetryMetrics, never()).retryScheduled();
    }

    @Test
    public void pendingJobDefersWithoutCallingExecutorWhenDispatchRetryIsPending() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        job.setDispatchNextRetryAt(new Date(System.currentTimeMillis() + 60_000));

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        // Still in backoff: must not even check dispatch order or call the executor.
        Assert.assertFalse(subject().runExecution(job));

        verify(tclService, never()).getNextFlow(any());
        verify(jobRepository, never()).isJobNextInDispatchOrder(anyInt(), anyBoolean());
        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void pendingJobFailsImmediatelyOnDispatchRetryableFailureWhenDispatchRetryIsDisabled() throws Exception {
        dispatchRetryProperties.setEnabled(false);
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doThrow(new DispatchRetryableException("GitHub rate-limited this request (429). Will retry.", null, null))
                .when(executorService).execute(any(), any(), any());

        // Master switch off: today's behaviour exactly - instant terminal failure, no backoff.
        Assert.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(0, job.getDispatchFailureCount());
        verify(dispatchRetryMetrics, never()).retryScheduled();
        verify(dispatchRetryMetrics, never()).budgetExhausted();
    }

    @Test
    public void successfulDispatchClearsPriorDispatchRetryState() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        job.setDispatchFailureCount(2);
        job.setDispatchLastError("previous attempt: GitHub returned a server error (503)");
        job.setDispatchNextRetryAt(new Date(System.currentTimeMillis() - 1_000));

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.queue, job.getStatus());
        Assertions.assertNull(job.getDispatchNextRetryAt());
        Assertions.assertNull(job.getDispatchLastError());
        // Attempt count is left as a historical record, not cleared on success.
        Assertions.assertEquals(2, job.getDispatchFailureCount());
    }

    @Test
    public void executorUnavailableDoesNotConsumeTheDispatchRetryBudget() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doThrow(new ExecutorUnavailableException("no ready executor")).when(executorService).execute(any(), any(), any());

        Assert.assertFalse(subject().runExecution(job));

        Assertions.assertEquals(0, job.getDispatchFailureCount());
        Assertions.assertNull(job.getDispatchNextRetryAt());
        verify(dispatchRetryMetrics, never()).retryScheduled();
        verify(dispatchRetryMetrics, never()).budgetExhausted();
        verify(dispatchRetryMetrics, never()).failureClassified(any());
    }

    @Test
    public void pendingJobDefersWithoutCallingExecutorWhenNotNextInDispatchOrder() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(false).when(jobRepository).isJobNextInDispatchOrder(job.getId(), true);
        doReturn(false).when(executorService).isEphemeralCandidate(any(), any());

        // An older job elsewhere is still waiting for the pool - this job must not even attempt
        // dispatch, so an older job never loses a race to a newer one.
        Assert.assertFalse(subject().runExecution(job));

        verify(executorService, times(0)).execute(any(), any(), any());
        verify(jobRepository, times(0)).save(any());
        verify(stepRepository, times(0)).save(any());
        verify(gitLabWebhookService, times(0)).sendCommitStatus(any(), any(), any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void anExecutorThatDidNotAnswerIsReportedAsUnreachable() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        stubPendingDispatch(job);
        doThrow(new ExecutorUnavailableException("connection refused", null, false, true))
                .when(executorService).execute(any(), any(), any());

        Assert.assertFalse(subject().runExecution(job));

        verify(scheduleJobService, times(1)).onExecutorUnavailable(job.getId(), true);
        verify(scheduleJobService, never()).onDispatched(anyInt());
    }

    @Test
    public void ephemeralJobIsDispatchedAheadOfAnOlderJobWaitingForTheSharedPool() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        stubPendingDispatch(job);
        doReturn(false).when(jobRepository).isJobNextInDispatchOrder(job.getId(), true);
        doReturn(true).when(executorService).isEphemeralCandidate(any(), any());
        doNothing().when(executorService).execute(any(), any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any(), any());
        verify(executorService, times(0)).execute(any(), any(), any());
        // It was not the head of the queue and frees no pool slot, so the head is not woken for it.
        verify(scheduleJobService, times(0)).wakeQueueHead();
        verify(scheduleJobService, times(0)).onDispatched(anyInt());
    }

    @Test
    public void jobThatTurnsOutToNeedThePoolIsAskedAgainWhenItWasLetPastTheGate() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        stubPendingDispatch(job);
        doReturn(false).when(jobRepository).isJobNextInDispatchOrder(job.getId(), true);
        doReturn(true).when(executorService).isEphemeralCandidate(any(), any());
        doNothing().when(executorService).execute(any(), any(), any(), any());

        subject().runExecution(job);

        ArgumentCaptor<java.util.function.BooleanSupplier> admission =
                ArgumentCaptor.forClass(java.util.function.BooleanSupplier.class);
        verify(executorService).execute(any(), any(), any(), admission.capture());
        // ExecutorService calls this only for a step that needs the shared pool: the same FIFO gate answers.
        Assert.assertFalse(admission.getValue().getAsBoolean());
        doReturn(true).when(jobRepository).isJobNextInDispatchOrder(job.getId(), true);
        Assert.assertTrue(admission.getValue().getAsBoolean());
    }

    @Test
    public void jobWaitsItsTurnWhenTheVariablesCannotBeReadToTellIfItIsEphemeral() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);
        stubPendingDispatch(job);
        doReturn(false).when(jobRepository).isJobNextInDispatchOrder(job.getId(), true);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"))
                .when(executorService).isEphemeralCandidate(any(), any());

        Assert.assertFalse(subject().runExecution(job));

        verify(executorService, times(0)).execute(any(), any(), any());
        verify(executorService, times(0)).execute(any(), any(), any(), any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    private void stubPendingDispatch(Job job) {
        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
    }

    @Test
    public void successfulPendingJobDispatchWakesTheNextDispatchableJobImmediately() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        Job nextJob = job(JobStatus.pending);
        nextJob.setId(job.getId() + 1);

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        verify(scheduleJobService, times(1)).onDispatched(job.getId());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void jobIsSkippedWhenAnotherWorkerAlreadyHoldsItsExecutionLock() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        // Simulate an overlapping Quartz firing for this same job id (e.g. the 30s recurring
        // trigger racing a wake-up one-shot) already holding the execution lock. Nothing about
        // the job's flow is stubbed beyond this, since runExecution must bail out before touching
        // tclService/jobRepository/executorService at all - not just before dispatch.
        doReturn(false).when(valueOperations).setIfAbsent(any(), any(), any(Duration.class));

        Assert.assertFalse(subject().runExecution(job));

        verify(tclService, times(0)).initJobConfiguration(any());
        verify(executorService, times(0)).execute(any(), any(), any());
        verify(jobRepository, times(0)).save(any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void jobIsSkippedWhenRedisIsUnreachable() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        // A Redis outage must fail closed (skip this run, retry later) rather than run
        // unprotected - a duplicate/overlapping run is worse than a delayed one.
        doThrow(new RedisConnectionFailureException("connection refused"))
                .when(valueOperations).setIfAbsent(any(), any(), any(Duration.class));

        Assert.assertFalse(subject().runExecution(job));

        verify(tclService, times(0)).initJobConfiguration(any());
        verify(executorService, times(0)).execute(any(), any(), any());
        verify(jobRepository, times(0)).save(any());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    public void pendingJobWithApprovalFlow(boolean newInstance) throws Exception {
        Job job = job(JobStatus.pending);
        Job configured = newInstance ? job(JobStatus.pending) : job;

        Flow flow = new Flow();
        flow.setType(FlowType.approval.name());
        flow.setTeam("ze-team");

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(configured).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(configured).when(jobRepository).save(any());

        Assert.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.waitingApproval, job.getStatus());
        Assertions.assertEquals("ze-team", configured.getApprovalTeam());
        InOrder order = inOrder(jobRepository, workspaceRepository, jobStatusChangeService);
        order.verify(jobRepository).save(configured);
        order.verify(workspaceRepository).updateLastJobStatus(any(), eq(JobStatus.waitingApproval), any());
        order.verify(jobStatusChangeService).publishStatus(configured);
        verify(workspaceRepository).updateLastJobStatus(any(), any(), any());
        verify(jobStatusChangeService).publishStatus(any());
        verify(jobNotificationTrigger).notifyStatusChanged(configured);
        verify(prCommentService, times(1)).postPlanAwaitingApproval(configured);
    }

    @Test
    public void fastFirstStepRefreshesTheWorkspaceOnceBeforePublishingApproval() throws Exception {
        Job pending = job(JobStatus.pending);
        Job configured = job(JobStatus.pending);
        Job live = job(JobStatus.pending);
        pending.getWorkspace().setId(UUID.randomUUID());
        configured.setWorkspace(pending.getWorkspace());
        live.setWorkspace(pending.getWorkspace());
        configured.setOrganization(pending.getOrganization());
        live.setOrganization(pending.getOrganization());

        Step completed = live.getStep().get(0);
        completed.setStatus(JobStatus.completed);
        Flow plan = new Flow();
        plan.setType(FlowType.terraformPlan.name());
        Flow approval = new Flow();
        approval.setType(FlowType.approval.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(configured, live).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(plan, approval).when(tclService).getNextFlow(any());
        doReturn(stepId.toString(), UUID.randomUUID().toString()).when(tclService).getCurrentStepId(any());
        doNothing().when(executorService).execute(any(), any(), any());
        doReturn(0).when(jobRepository).markDispatched(eq(pending.getId()), eq(stepId), any());
        doReturn(Optional.of(live)).when(jobRepository).findById(pending.getId());
        doReturn(Optional.of(completed)).when(stepRepository).findById(stepId);
        doReturn(live).when(jobRepository).save(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(pending));

        Assertions.assertEquals(JobStatus.waitingApproval, pending.getStatus());
        InOrder order = inOrder(jobRepository, workspaceRepository, jobStatusChangeService);
        order.verify(jobRepository).markDispatched(eq(pending.getId()), eq(stepId), any());
        order.verify(jobRepository).save(live);
        order.verify(workspaceRepository).updateLastJobStatus(eq(pending.getWorkspace().getId()), eq(JobStatus.waitingApproval), any());
        order.verify(jobStatusChangeService).publishStatus(live);
        verify(workspaceRepository).updateLastJobStatus(any(), any(), any());
        verify(jobStatusChangeService).publishStatus(any());
        verify(jobNotificationTrigger).notifyStatusChanged(live);
        verify(prCommentService).postPlanAwaitingApproval(live);
        verify(executorService).execute(any(), any(), any());
        verifyLockReleasedOnce(pending);
    }

    @Test
    public void fastExecutorPolicyWaitIsNotPublishedAgainByTheScheduler() throws Exception {
        Job pending = job(JobStatus.pending);
        Job configured = job(JobStatus.pending);
        Job live = job(JobStatus.waitingApproval);
        pending.getWorkspace().setId(UUID.randomUUID());
        configured.setWorkspace(pending.getWorkspace());
        live.setWorkspace(pending.getWorkspace());
        configured.setOrganization(pending.getOrganization());
        live.setOrganization(pending.getOrganization());

        // The executor reported a soft-mandatory violation through Elide before dispatch returned.
        Step completed = live.getStep().get(0);
        completed.setStatus(JobStatus.completed);
        Flow plan = new Flow();
        plan.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList())).when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(configured).when(tclService).initJobConfiguration(pending);
        doReturn(plan).when(tclService).getNextFlow(configured);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(configured);
        doNothing().when(executorService).execute(configured, stepId.toString(), plan);
        lenient().doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(0).when(jobRepository).markDispatched(eq(pending.getId()), eq(stepId), any());
        doReturn(Optional.of(live)).when(jobRepository).findById(pending.getId());
        doReturn(Optional.of(completed)).when(stepRepository).findById(stepId);

        Assertions.assertTrue(subject().runExecution(pending));

        Assertions.assertEquals(JobStatus.waitingApproval, pending.getStatus());
        verify(executorService).execute(configured, stepId.toString(), plan);
        verify(jobRepository).markDispatched(eq(pending.getId()), eq(stepId), any());
        verify(jobRepository, never()).save(any());
        verify(jobStatusChangeService, never()).publishStatus(any());
        verify(workspaceRepository, never()).updateLastJobStatus(any(), any(), any());
        verify(jobNotificationTrigger, never()).notifyStatusChanged(any());
        verify(prCommentService, never()).postPlanAwaitingApproval(any());
        verifyLockReleasedOnce(pending);
    }

    @Test
    public void pendingJobWithAutoApplyFlow() throws Exception {
        Job job = job(JobStatus.pending);
        job.setAutoApply(true);

        Flow flow = new Flow();
        flow.setType(FlowType.approval.name());
        flow.setTeam("ze-team");

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
        Assertions.assertEquals("", job.getApprovalTeam());
    }

    @Test
    public void autoApplyJobWaitsForApprovalWhilePolicyBlocksIt() throws Exception {
        Job job = job(JobStatus.pending);
        job.setAutoApply(true);

        Flow flow = new Flow();
        flow.setType(FlowType.approval.name());
        flow.setTeam("ze-team");

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(Optional.of("Job 1 cannot be approved: policy")).when(policyApprovalGuard).blockingReason(any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.waitingApproval, job.getStatus());
        Assertions.assertEquals("ze-team", job.getApprovalTeam());
        verify(jobStatusChangeService).publishStatus(job);
    }

    @Test
    public void jobThatIsNotAutoAppliedDoesNotAskThePolicyGuardBeforeWaiting() throws Exception {
        Job job = job(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.approval.name());
        flow.setTeam("ze-team");

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());

        Assert.assertTrue(subject().runExecution(job));

        verify(policyApprovalGuard, never()).blockingReason(any());
        Assertions.assertEquals(JobStatus.waitingApproval, job.getStatus());
    }

    @Test
    public void pendingJobWithDisableWorkspace() throws Exception {
        Job job = job(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.disableWorkspace.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(1).when(workspaceRepository).markDeletedAndRename(any(), anyString());
        doReturn(job).when(jobRepository).save(any());
        doNothing().when(softDeleteService).disableWorkspaceSchedules(any());
        doNothing().when(softDeleteService).syncSharedWebhookOfDeletedWorkspace(any());

        Assert.assertTrue(subject().runExecution(job));

        verify(softDeleteService, times(1)).disableWorkspaceSchedules(job.getWorkspace());
        verify(softDeleteService).syncSharedWebhookOfDeletedWorkspace(job.getWorkspace());
        verify(workspaceRepository).markDeletedAndRename(eq(job.getWorkspace().getId()), anyString());
        Assertions.assertEquals(JobStatus.completed, job.getStatus());
        Assertions.assertEquals(true, job.getWorkspace().isDeleted());
    }

    @Test
    public void pendingJobWithScheduleTemplate() throws Exception {
        Job job = job(JobStatus.pending);

        UUID tId = UUID.randomUUID();
        Template template = new Template();
        template.setId(tId);
        template.setName("ze-template");

        ScheduleTemplate schedTemplate = new ScheduleTemplate();
        schedTemplate.setName(template.getName());
        schedTemplate.setSchedule("0 * * * *");

        Flow flow = new Flow();
        flow.setType(FlowType.scheduleTemplates.name());
        flow.setTemplates(Collections.singletonList(schedTemplate));

        UUID sId = UUID.randomUUID();

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(job.getStep().get(0)).when(stepRepository).getReferenceById(any());
        doReturn(null).when(stepRepository).save(any());
        doReturn(template).when(templateRepository).getByOrganizationNameAndName(any(), any());
        doAnswer(input -> {
            Schedule s = input.getArgument(0);
            s.setId(sId);
            return s;
        }).when(scheduleRepository).save(any());
        doNothing().when(scheduleJobService).createJobTrigger(any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(scheduleJobService, times(1)).createJobTrigger(schedTemplate.getSchedule(), sId.toString());
        Assertions.assertEquals(JobStatus.pending, job.getStatus());
        Assertions.assertEquals(JobStatus.completed, job.getStep().get(0).getStatus());
    }

    @Test
    public void pendingJobReferencingUnknownTemplate() throws Exception {
        Job job = job(JobStatus.pending);

        ScheduleTemplate schedTemplate = new ScheduleTemplate();
        schedTemplate.setName("deleted-template");
        schedTemplate.setSchedule("0 * * * *");

        Flow flow = new Flow();
        flow.setType(FlowType.scheduleTemplates.name());
        flow.setTemplates(Collections.singletonList(schedTemplate));

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(null).when(templateRepository).getByOrganizationNameAndName(any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
    }

    @Test
    public void pendingJobWithBrokenTemplate() throws Exception {
        Job job = job(JobStatus.pending);

        Flow flow = new Flow();
        flow.setType(FlowType.yamlError.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.unknown, null);
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
    }

    @Test
    public void pendingJobWithNoMoreStepsIsHandedToTheReconciliationRoutine() {
        Job job = job(JobStatus.pending);

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(null).when(tclService).getNextFlow(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult(
                job.getId(), JobStatus.pending,
                io.terrakube.api.plugin.scheduler.reconciliation.DerivedOutcome.COMPLETED,
                JobStatus.completed,
                io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult.ReconciliationDisposition.APPLIED,
                java.util.List.of()))
                .when(jobReconciliationService).reconcile(job.getId(), false);
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(jobReconciliationService, times(1)).reconcile(job.getId(), false);
        verify(jobStatusChangeService, never()).publishStatus(any());
        // the shared routine owns the status transition + event; the scheduler still runs the
        // VCS-status / PR-comment / history-prune tail that completeJob used to
        Assertions.assertEquals(JobStatus.completed, job.getStatus());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.completed, null);
        verify(globalVarRepository, times(1)).findByOrganization(any());
    }

    @Test
    public void approvedJobWithNoMoreStepsIsReconciledInsteadOfStranded() {
        Job job = job(JobStatus.approved);

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doNothing().when(workspaceVariableValidationService).validateWorkspaceVariables(any());
        doReturn(null).when(tclService).getNextFlow(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult(
                job.getId(), JobStatus.approved,
                io.terrakube.api.plugin.scheduler.reconciliation.DerivedOutcome.ANOMALY, null,
                io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult.ReconciliationDisposition.HELD_ANOMALY,
                java.util.List.of()))
                .when(jobReconciliationService).reconcile(job.getId(), false);

        // anomaly -> keep the trigger (return false), do not touch VCS
        Assert.assertFalse(subject().runExecution(job));
        verify(jobReconciliationService, times(1)).reconcile(job.getId(), false);
        verify(gitLabWebhookService, times(0)).sendCommitStatus(any(), any(), any());
    }

    @Test
    public void perTargetFifoFlagOffAsksTheGlobalQueue() throws Exception {
        reconciliationProperties.setPerTargetFifoEnabled(false);
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(false).when(jobRepository).isJobNextInDispatchOrder(job.getId(), false);
        doReturn(false).when(executorService).isEphemeralCandidate(any(), any());

        Assert.assertFalse(subject().runExecution(job));

        verify(jobRepository, times(1)).isJobNextInDispatchOrder(job.getId(), false);
        verify(jobRepository, never()).isJobNextInDispatchOrder(anyInt(), eq(true));
        verify(executorService, never()).execute(any(), any(), any());
    }

    @Test
    public void admissionGuardFlagSelectsTheExecutableDispatchQuery() {
        reconciliationProperties.setAdmissionGuardEnabled(true);
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(false).when(jobRepository).isJobNextInDispatchOrderExecutable(job.getId(), true);
        doReturn(false).when(executorService).isEphemeralCandidate(any(), any());

        Assert.assertFalse(subject().runExecution(job));

        verify(jobRepository, times(1)).isJobNextInDispatchOrderExecutable(job.getId(), true);
        verify(jobRepository, times(0)).isJobNextInDispatchOrder(anyInt(), anyBoolean());
    }

    @Test
    public void approvedJob() throws Exception {
        Job job = job(JobStatus.approved);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        verify(jobRepository, times(1)).save(job);
        verify(jobRepository, times(1)).markDispatched(eq(job.getId()), eq(stepId), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void approvedJobFailsOnExecutionError() throws Exception {
        Job job = job(JobStatus.approved);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(Optional.of(job.getStep().get(0))).when(stepRepository).findById(any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doThrow(new ExecutionException(new Exception("Boom!"))).when(executorService).execute(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        // TODO Could be true with no extra scheduling, because we know we are done
        Assert.assertTrue(subject().runExecution(job));

        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.unknown, null);
        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
    }

    @Test
    public void approvedJobRetriesWhenExecutorUnavailable() throws Exception {
        Job job = job(JobStatus.approved);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doThrow(new ExecutorUnavailableException("no ready executor")).when(executorService).execute(any(), any(), any());

        // No free executor should leave the job in place for the next Quartz retry
        // (JOB_CONTEXT_INTERVAL), not fail it outright.
        Assert.assertFalse(subject().runExecution(job));

        verify(stepRepository, times(0)).save(any());
        verify(gitLabWebhookService, times(0)).sendCommitStatus(any(), any(), any());
        Assertions.assertEquals(JobStatus.approved, job.getStatus());
    }

     @Test
     public void completedJobWithHistoryGloballyVar() throws Exception {
         Job job = job(JobStatus.completed);
         Job prev1 = job(JobStatus.completed);
         prev1.setId(4710);
         Job prev2 = job(JobStatus.completed);
         prev2.setId(4709);

         Globalvar globalVar = new Globalvar();
         globalVar.setKey("KEEP_JOB_HISTORY");
         globalVar.setCategory(Category.ENV);
         globalVar.setValue("1");

         doReturn(Collections.singletonList(globalVar)).when(globalVarRepository).findByOrganization(any());
         doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

         doReturn(false).when(tclService).isTemplatePlanOnly(any());
         doReturn(Optional.of(Collections.emptyList()))
                 .when(jobRepository)
                 .findByWorkspaceAndStatusNotInAndIdLessThan(
                         any(Workspace.class),
                         anyList(),
                         anyInt());
         doReturn(Optional.of(List.of(prev1, prev2)))
                 .when(jobRepository)
                 .findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(
                         any(Workspace.class),
                         anyList(),
                         anyInt());
         doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
         doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
         doNothing().when(jobRepository).delete(any());
          // Passed directly to other mock, so list does not matter
         doReturn(Collections.emptyList()).when(stepRepository).findByJobId(anyInt());
         doNothing().when(stepRepository).deleteAll(anyList());

         doNothing().when(scheduleJobService).deleteJobContext(anyInt());

         Assert.assertTrue(subject().runExecution(job));
         verify(scheduleJobService, times(1)).deleteJobContext(prev2.getId());

         verify(jobRepository, times(1)).delete(any()); // Ensure we do not delete anything else
         verify(jobRepository, times(1)).delete(prev2);
     }

    @Test
    public void completedJobWithHistoryWorkspaceVar() throws Exception {
        Job job = job(JobStatus.completed);
        Job prev1 = job(JobStatus.completed);
        prev1.setId(4710);
        Job prev2 = job(JobStatus.completed);
        prev2.setId(4709);

        Variable variable = new Variable();
        variable.setKey("KEEP_JOB_HISTORY");
        variable.setCategory(Category.ENV);
        variable.setValue("1");

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.singletonList(variable))).when(variableRepository).findByWorkspace(any());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(Optional.of(List.of(prev1, prev2)))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doNothing().when(jobRepository).delete(any());
        // Passed directly to other mock, so list does not matter
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(anyInt());
        doNothing().when(stepRepository).deleteAll(anyList());

        doNothing().when(scheduleJobService).deleteJobContext(anyInt());

        Assert.assertTrue(subject().runExecution(job));
        verify(scheduleJobService, times(1)).deleteJobContext(prev2.getId());

        verify(jobRepository, times(1)).delete(any()); // Ensure we do not delete anything else
        verify(jobRepository, times(1)).delete(prev2);
    }

    @Test
    public void completedJobWithHistorySoftDelete() throws Exception {
        Job job = job(JobStatus.completed);
        Job prev1 = job(JobStatus.completed);
        prev1.setId(4710);
        Job prev2 = job(JobStatus.completed);
        prev2.setId(4709);

        Globalvar keepHistory = new Globalvar();
        keepHistory.setKey("KEEP_JOB_HISTORY");
        keepHistory.setCategory(Category.ENV);
        keepHistory.setValue("1");

        Globalvar softDelete = new Globalvar();
        softDelete.setKey("KEEP_JOB_HISTORY_SOFT_DELETE");
        softDelete.setCategory(Category.ENV);
        softDelete.setValue("true");

        doReturn(List.of(keepHistory, softDelete)).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(Optional.of(List.of(prev1, prev2)))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doReturn(job).when(jobRepository).save(any());
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(anyInt());

        doNothing().when(scheduleJobService).deleteJobContext(anyInt());

        Assert.assertTrue(subject().runExecution(job));
        verify(scheduleJobService, times(1)).deleteJobContext(prev2.getId());

        // prev2 should be soft deleted (flagged), never hard deleted
        verify(jobRepository, never()).delete(any());
        verify(jobRepository, times(1)).save(prev2);
        Assertions.assertTrue(prev2.isDeleted());
        Assertions.assertFalse(prev1.isDeleted());
    }

    @Test
    public void orphanedTriggerSelfDeschedules() throws Exception {
        // The Job row was deleted after this trigger was scheduled (e.g. KEEP_JOB_HISTORY
        // pruning winning the race against the job's own terminal-status cleanup tick, or a
        // soft delete hiding the row via the entity's @SQLRestriction), so execute()'s
        // findById() comes back empty. The fire must remove the orphaned Quartz context
        // instead of failing on every refire forever.
        JobDetail jobDetail = mock(JobDetail.class);
        JobDataMap dataMap = new JobDataMap();
        dataMap.put(ScheduleJob.JOB_ID, 4711);
        dataMap.put("isTriggerFromStatusChange", "false");
        Scheduler scheduler = mock(Scheduler.class);
        JobExecutionContext context = mock(JobExecutionContext.class);
        doReturn(jobDetail).when(context).getJobDetail();
        doReturn(dataMap).when(jobDetail).getJobDataMap();
        doReturn(scheduler).when(context).getScheduler();
        doReturn(true).when(scheduler).deleteJob(any(JobKey.class));

        doReturn(Optional.empty()).when(jobRepository).findById(4711);

        Assertions.assertDoesNotThrow(() -> subject().execute(context));

        verify(scheduler, times(1)).deleteJob(new JobKey(ScheduleJobService.PREFIX_JOB_CONTEXT + 4711));
    }

    @Test
    public void aQueueHeadWakeReleasesItsPendingWakeWhenItStarts() throws Exception {
        JobDetail jobDetail = mock(JobDetail.class);
        JobDataMap dataMap = new JobDataMap();
        dataMap.put(ScheduleJob.JOB_ID, 4711);
        dataMap.put("isTriggerFromStatusChange", "true");
        dataMap.put("identity", ScheduleJobService.PREFIX_JOB_CONTEXT + "4711_wake");
        dataMap.put(ScheduleJobService.QUEUE_HEAD_WAKE, "true");
        Scheduler scheduler = mock(Scheduler.class);
        JobExecutionContext context = mock(JobExecutionContext.class);
        doReturn(jobDetail).when(context).getJobDetail();
        doReturn(dataMap).when(jobDetail).getJobDataMap();
        doReturn(scheduler).when(context).getScheduler();
        doReturn(Optional.empty()).when(jobRepository).findById(4711);

        subject().execute(context);

        verify(scheduleJobService, times(1)).onQueueHeadWakeStarted(4711);
    }

    @Test
    public void otherRunsLeaveThePendingWakeAlone() throws Exception {
        JobDetail jobDetail = mock(JobDetail.class);
        JobDataMap dataMap = new JobDataMap();
        dataMap.put(ScheduleJob.JOB_ID, 4711);
        dataMap.put("isTriggerFromStatusChange", "false");
        Scheduler scheduler = mock(Scheduler.class);
        JobExecutionContext context = mock(JobExecutionContext.class);
        doReturn(jobDetail).when(context).getJobDetail();
        doReturn(dataMap).when(jobDetail).getJobDataMap();
        doReturn(scheduler).when(context).getScheduler();
        doReturn(Optional.empty()).when(jobRepository).findById(4711);

        subject().execute(context);

        verify(scheduleJobService, never()).onQueueHeadWakeStarted(anyInt());
    }

    @Test
    public void completedJobIncludesRunSummaryInCommitStatus() {
        Job job = job(JobStatus.completed);
        doReturn(Optional.of("Plan: 2 to add, 0 to change, 1 to destroy."))
                .when(prCommentService).extractRunSummary(job);
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        subject().updateJobStatusOnVcs(job, JobStatus.completed);

        verify(gitLabWebhookService, times(1))
                .sendCommitStatus(job, JobStatus.completed, "Plan: 2 to add, 0 to change, 1 to destroy.");
    }

    @Test
    public void completedJob() {
        Job job = job(JobStatus.completed);

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.completed, null);
        Assertions.assertEquals(JobStatus.notExecuted, job.getStep().get(0).getStatus());
    }

    @Test
    public void executeReleasesTheExecutionLockOnlyAfterProcessingCompletes() throws Exception {
        // Reproduces (and now guards against a different way of reintroducing) a race a live run
        // once exposed: two overlapping firings for the same job both read it as "pending" and
        // both ran completeJob(). The original root cause was the execution lock releasing (inside
        // execute()) before a single surrounding @Transactional commit had actually finished, so a
        // second firing could acquire the freed lock and read pre-commit (stale) state. execute()
        // no longer wraps doRunExecution in one transaction at all (see the class comment on
        // ScheduleJob) - every write it makes (jobRepository.save, workspaceRepository.save, etc.)
        // is its own already-committed call by the time it returns, via Spring Data's own
        // per-repository-method transaction. What this test proves instead: the lock is still held
        // across the entire operation - acquired before job loading, released only after every
        // write doRunExecution makes has already happened - so there's no window for a second
        // firing to see a state this firing hasn't finished writing yet.
        Job job = job(JobStatus.completed);
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doReturn(Optional.of(job)).when(jobRepository).findById(job.getId());
        lenient().doReturn(true).when(redisTemplate).delete(anyString());

        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJob.JOB_ID, job.getId());
        jobDataMap.put("isTriggerFromStatusChange", "false");
        JobDetail jobDetail = mock(JobDetail.class, new FailUnkownMethod<JobDetail>());
        doReturn(jobDataMap).when(jobDetail).getJobDataMap();
        Scheduler quartzScheduler = mock(Scheduler.class, new FailUnkownMethod<Scheduler>());
        doReturn(true).when(quartzScheduler).deleteJob(any());
        JobExecutionContext jobExecutionContext = mock(JobExecutionContext.class, new FailUnkownMethod<JobExecutionContext>());
        doReturn(jobDetail).when(jobExecutionContext).getJobDetail();
        doReturn(quartzScheduler).when(jobExecutionContext).getScheduler();
        doReturn("InstanceId").when(jobExecutionContext).getFireInstanceId();

        InOrder inOrder = inOrder(valueOperations, jobRepository, workspaceRepository, redisTemplate);

        subject().execute(jobExecutionContext);

        inOrder.verify(valueOperations).setIfAbsent(any(), any(), any(Duration.class)); // lock acquired
        inOrder.verify(jobRepository).findById(job.getId());                            // job loaded
        inOrder.verify(workspaceRepository).updateLastJobStatus(any(), any(), any()); // status update committed before the lock is released
        inOrder.verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(ExecutionLease.lockKey(job.getId()))), any(Object[].class)); // lock released last
    }

    @Test
    public void failedJob() {
        Job job = job(JobStatus.failed);

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.failed, null);
        Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus());
    }

    @Test
    public void nonActionableStatusJob() {
        Job job = job(JobStatus.queue);

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());

        // Seems odd that we do not remove the job from the scheduler?
        Assert.assertFalse(subject().runExecution(job));

        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void bypassQueueJob_bypassesWaitingApproval() throws Exception {
        Job job = job(JobStatus.pending);
        job.setTemplateReference("plan-only-template");

        Job previousJob = job(JobStatus.waitingApproval);
        previousJob.setId(4710);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(true).when(tclService).isTemplatePlanOnly("plan-only-template");
        doReturn(false).when(tclService).isCliTemplate("plan-only-template");
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void bypassQueueJob_waitsForActiveApply() {
        Job job = job(JobStatus.pending);
        job.setTemplateReference("plan-only-template");

        Job runningJob = job(JobStatus.running);
        runningJob.setId(4710);
        runningJob.setTcl(java.util.Base64.getEncoder().encodeToString(
            "flow:\n  - type: terraformApply\n    step: 100".getBytes()));

        Step runningStep = new Step();
        runningStep.setId(UUID.randomUUID());
        runningStep.setStatus(JobStatus.running);
        runningStep.setStepNumber(100);

        doReturn(true).when(tclService).isTemplatePlanOnly("plan-only-template");
        doReturn(false).when(tclService).isCliTemplate("plan-only-template");
        doReturn(Optional.of(Collections.singletonList(runningJob)))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(Collections.singletonList(runningStep))
                .when(stepRepository)
                .findByJobId(runningJob.getId());
        doReturn(FlowType.terraformApply.name())
                .when(tclService)
                .getFlowTypeForStep(any(Job.class), anyInt());

        Assert.assertFalse(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void bypassQueueJob_proceedsWhenPreviousJobRunningPlan() throws Exception {
        Job job = job(JobStatus.pending);
        job.setTemplateReference("plan-only-template");

        Job runningJob = job(JobStatus.running);
        runningJob.setId(4710);
        runningJob.setTcl(java.util.Base64.getEncoder().encodeToString(
            "flow:\n  - type: terraformPlan\n    step: 100".getBytes()));

        Step runningStep = new Step();
        runningStep.setId(UUID.randomUUID());
        runningStep.setStatus(JobStatus.running);
        runningStep.setStepNumber(100);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(true).when(tclService).isTemplatePlanOnly("plan-only-template");
        doReturn(false).when(tclService).isCliTemplate("plan-only-template");
        doReturn(Optional.of(Collections.singletonList(runningJob)))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(Collections.singletonList(runningStep))
                .when(stepRepository)
                .findByJobId(runningJob.getId());
        doReturn(FlowType.terraformPlan.name())
                .when(tclService)
                .getFlowTypeForStep(any(Job.class), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void nonBypassQueueJob_usesNormalQueueLogic() {
        Job job = job(JobStatus.pending);
        job.setTemplateReference("normal-template");

        Job previousJob = job(JobStatus.waitingApproval);
        previousJob.setId(4710);

        doReturn(false).when(tclService).isTemplatePlanOnly("normal-template");
        doReturn(Optional.of(Collections.singletonList(previousJob)))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());

        Assert.assertFalse(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void lockedWorkspaceBlocksUnrelatedJob() {
        Job job = job(JobStatus.pending);
        job.getWorkspace().setLocked(true);
        job.getWorkspace().setLockDescription("Locked by PR #99 apply");

        Assert.assertFalse(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.pending, job.getStatus());
    }

    @Test
    public void lockedWorkspaceAllowsItsOwnPrApplyJobToProceed() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPrNumber(4);
        job.setAutoApply(true);
        job.getWorkspace().setLocked(true);
        job.getWorkspace().setLockDescription(WebhookService.buildPrApplyLockDescription(4));

        Flow flow = new Flow();
        flow.setType(FlowType.terraformApply.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());

        Assert.assertTrue(subject().runExecution(job));

        verify(executorService, times(1)).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.queue, job.getStatus());
    }

    @Test
    public void completedPrApplyJobUnlocksItsOwnWorkspaceLock() {
        Job job = job(JobStatus.completed);
        job.setPrNumber(4);
        job.setAutoApply(true);
        job.getWorkspace().setLocked(true);
        job.getWorkspace().setLockDescription(WebhookService.buildPrApplyLockDescription(4));

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        // Deliberately stubbed true: postPrCommentIfNeeded must route on job.isAutoApply(), not on
        // whether the workspace's default template happens to look plan-only to tclService, or an
        // apply-via-PR-comment job silently reuses/updates the existing plan comment instead of
        // posting its own apply result (the bug this test guards against).
        doReturn(true).when(tclService).isTemplatePlanOnly(any());
        doReturn(false).when(tclService).isCliTemplate(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doNothing().when(prCommentService).postApplyResult(any());
        doNothing().when(prCommentService).acknowledgeCompletion(any());

        Assert.assertTrue(subject().runExecution(job));

        verify(prCommentService, times(1)).postApplyResult(job);
        verify(prCommentService, never()).postPlanResult(any());
        verify(prCommentService, times(1)).acknowledgeCompletion(job);
        Assertions.assertFalse(job.getWorkspace().isLocked());
        Assertions.assertNull(job.getWorkspace().getLockDescription());
    }

    @Test
    public void completedNonAutoApplyPrJobPostsPlanResult() {
        Job job = job(JobStatus.completed);
        job.setPrNumber(4);
        job.setAutoApply(false);

        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());

        // Deliberately stubbed false: a plan-triggered PR job must still post a plan result even if
        // tclService considers the template not plan-only, since the routing no longer consults it.
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doNothing().when(prCommentService).postPlanResult(any());
        doNothing().when(prCommentService).acknowledgeCompletion(any());

        Assert.assertTrue(subject().runExecution(job));

        verify(prCommentService, times(1)).postPlanResult(job);
        verify(prCommentService, never()).postApplyResult(any());
    }

    private void stubRejectedTeardown(Job job) {
        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository)
                .findByWorkspaceAndStatusNotInAndIdLessThan(
                        any(Workspace.class),
                        anyList(),
                        anyInt());
        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.of(Collections.emptyList())).when(variableRepository).findByWorkspace(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(job.getStep()).when(stepRepository).findByJobId(anyInt());
        doReturn(null).when(stepRepository).save(any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
    }

    private Flow approvalFlowWithOnReject() {
        Command onRejectCommand = new Command();
        onRejectCommand.setRuntime("BASH");
        onRejectCommand.setPriority(100);
        onRejectCommand.setAfter(true);
        onRejectCommand.setScript("echo rejected");

        Flow flow = new Flow();
        flow.setType(FlowType.approval.name());
        flow.setStep(150);
        flow.setTeam("TERRAKUBE_ADMIN");
        flow.setOnReject(List.of(onRejectCommand));
        return flow;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = JobStatus.class, names = {"completed", "failed"})
    void terminalPullJobRetriesAfterWorkspaceHold(JobStatus status) {
        Job job = job(status);
        PullExecutorService pull = mock(PullExecutorService.class);
        var scheduler = terminalPullScheduler(job, pull);
        doReturn(true).when(pull).holds(any());
        doNothing().when(scheduleJobService).ensureTerminalRetry(job);
        Assertions.assertFalse(scheduler.runExecution(job));
        verify(scheduleJobService).ensureTerminalRetry(job);
    }

    @Test
    void failedRejectionRestoresRetryAndPreservesOriginalDatabaseFailure() {
        Job job = job(JobStatus.rejected);
        PullExecutorService pull = mock(PullExecutorService.class);
        var scheduler = terminalPullScheduler(job, pull);
        var database = new org.springframework.dao.DataAccessResourceFailureException("lease lookup failed");
        var quartz = new IllegalStateException("retry unavailable");
        doThrow(database).when(pull).holds(any());
        doThrow(quartz).when(scheduleJobService).ensureTerminalRetry(job);
        var thrown = Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> scheduler.runExecution(job));
        Assertions.assertSame(database, thrown);
        Assertions.assertArrayEquals(new Throwable[] {quartz}, thrown.getSuppressed());
        verify(scheduleJobService).ensureTerminalRetry(job);
    }

    private ScheduleJob rejectedPullScheduler(Job job, PullExecutorService pull) {
        stubRejectedTeardown(job);
        doReturn(approvalFlowWithOnReject()).when(tclService).getNextFlow(job);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(job);
        return terminalPullScheduler(job, pull);
    }

    private ScheduleJob terminalPullScheduler(Job job, PullExecutorService pull) {
        Agent agent = new Agent();
        agent.setDispatchMode(Agent.DispatchMode.PULL);
        job.getWorkspace().setId(UUID.randomUUID());
        job.getWorkspace().setInheritAgent(false);
        job.getWorkspace().setAgent(agent);
        var scheduler = subject();
        org.springframework.test.util.ReflectionTestUtils.setField(scheduler, "pull", pull);
        return scheduler;
    }

    @Test
    void pullRejectionWaitsForCapacityAndNeverRepeatsAnAcceptedHook() throws Exception {
        Job job = job(JobStatus.rejected);
        doNothing().when(scheduleJobService).ensureTerminalRetry(job);
        PullExecutorService pull = mock(PullExecutorService.class);
        var scheduler = rejectedPullScheduler(job, pull);
        doReturn(HookState.UNCLAIMED, HookState.UNCLAIMED, HookState.WAITING, HookState.DONE)
                .when(pull).rejectionHook(stepId.toString());
        doThrow(new DispatchNotClaimedException("busy"), new DispatchNotClaimedException("offered"))
                .when(executorService).execute(any(), any(), any());
        Assertions.assertFalse(scheduler.runExecution(job));
        Assertions.assertFalse(scheduler.runExecution(job));
        Assertions.assertFalse(scheduler.runExecution(job));
        Assertions.assertEquals(JobStatus.pending, job.getStep().getFirst().getStatus());
        Assertions.assertTrue(scheduler.runExecution(job));
        verify(executorService, times(2)).execute(any(), any(), any());
        verify(scheduleJobService, times(3)).ensureTerminalRetry(job);
        Assertions.assertEquals(JobStatus.rejected, job.getStep().getFirst().getStatus());
        Assertions.assertEquals(JobStatus.rejected, job.getStatus());
    }

    @Test
    void laterApprovalsCannotRunTheirHooksAfterTheFirstWorkerReportsRejection() throws Exception {
        Job job = job(JobStatus.rejected);
        doNothing().when(scheduleJobService).ensureTerminalRetry(job);
        Step first = job.getStep().getFirst();
        first.setStepNumber(150);
        Step second = addApplyStep(job);
        second.setStepNumber(250);
        PullExecutorService pull = mock(PullExecutorService.class);
        var scheduler = rejectedPullScheduler(job, pull);
        doReturn(HookState.UNCLAIMED).when(pull).rejectionHook(stepId.toString());
        doThrow(new DispatchNotClaimedException("offered")).when(executorService).execute(any(), any(), any());
        Assertions.assertFalse(scheduler.runExecution(job));
        Assertions.assertEquals(JobStatus.notExecuted, second.getStatus());
        first.setStatus(JobStatus.rejected);
        doReturn(null).when(tclService).getNextFlow(job);
        Assertions.assertTrue(scheduler.runExecution(job));
        verify(executorService).execute(any(), any(), any());
    }

    @Test
    void pullRejectionStopsWaitingWhenNoRunnerArrives() throws Exception {
        Job job = job(JobStatus.rejected);
        job.setUpdatedDate(DateUtils.addMinutes(new Date(), -6));
        PullExecutorService pull = mock(PullExecutorService.class);
        var scheduler = rejectedPullScheduler(job, pull);
        doReturn(HookState.UNCLAIMED).when(pull).rejectionHook(stepId.toString());
        Assertions.assertTrue(scheduler.runExecution(job));
        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.rejected, job.getStep().getFirst().getStatus());
    }

    @Test
    public void rejectedJobExecutesOnRejectCommands() throws Exception {
        Job job = job(JobStatus.rejected);
        Flow flow = approvalFlowWithOnReject();

        stubRejectedTeardown(job);
        doReturn(flow).when(tclService).getNextFlow(job);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(job);
        doNothing().when(executorService).execute(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        ArgumentCaptor<Flow> flowCaptor = ArgumentCaptor.forClass(Flow.class);
        verify(executorService, times(1)).execute(any(), any(), flowCaptor.capture());
        Assertions.assertEquals(flow.getOnReject(), flowCaptor.getValue().getCommands());
        Assertions.assertEquals(JobStatus.rejected, job.getStatus());
        Assertions.assertEquals(JobStatus.rejected, job.getStep().get(0).getStatus());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.failed, null);
    }

    @Test
    public void rejectedJobWithoutOnRejectDoesNotCallExecutor() throws Exception {
        Job job = job(JobStatus.rejected);
        Flow flow = approvalFlowWithOnReject();
        flow.setOnReject(null);

        stubRejectedTeardown(job);
        doReturn(flow).when(tclService).getNextFlow(job);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(job);

        Assertions.assertTrue(subject().runExecution(job));

        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.rejected, job.getStatus());
        Assertions.assertEquals(JobStatus.rejected, job.getStep().get(0).getStatus());
    }

    @Test
    public void rejectedJobTeardownSurvivesOnRejectDispatchFailure() throws Exception {
        Job job = job(JobStatus.rejected);
        Flow flow = approvalFlowWithOnReject();

        stubRejectedTeardown(job);
        doReturn(flow).when(tclService).getNextFlow(job);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(job);
        doThrow(new ExecutionException(new Exception("Boom!"))).when(executorService).execute(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.rejected, job.getStatus());
        Assertions.assertEquals(JobStatus.rejected, job.getStep().get(0).getStatus());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(job, JobStatus.failed, null);
    }

    @Test
    void rejectedPushJobClosesStepsAndReportsStatusWhenFlowLookupFails() throws Exception {
        Job job = job(JobStatus.rejected);
        Agent agent = new Agent();
        agent.setDispatchMode(Agent.DispatchMode.PUSH);
        job.getWorkspace().setInheritAgent(false);
        job.getWorkspace().setAgent(agent);
        Step apply = addApplyStep(job);
        stubRejectedTeardown(job);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("flow lookup failed"))
                .when(tclService).getNextFlow(job);

        Assertions.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.notExecuted, job.getStep().getFirst().getStatus());
        Assertions.assertEquals(JobStatus.notExecuted, apply.getStatus());
        verify(executorService, never()).execute(any(), any(), any());
        verify(gitLabWebhookService).sendCommitStatus(job, JobStatus.failed, null);
    }

    private Step addApplyStep(Job job) {
        Step applyStep = new Step();
        applyStep.setId(UUID.randomUUID());
        applyStep.setStatus(JobStatus.pending);
        job.setStep(List.of(job.getStep().get(0), applyStep));
        return applyStep;
    }

    @Test
    public void rejectedJobRejectsApprovalStepAndDoesNotExecuteLaterSteps() throws Exception {
        Job job = job(JobStatus.rejected);
        Step approvalStep = job.getStep().get(0);
        Step applyStep = addApplyStep(job);
        Flow flow = approvalFlowWithOnReject();

        stubRejectedTeardown(job);
        doAnswer(invocation -> approvalStep.getStatus() == JobStatus.pending ? flow : null)
                .when(tclService).getNextFlow(job);
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(job);
        doAnswer(invocation -> {
            approvalStep.setStatus(JobStatus.running);
            return null;
        }).when(executorService).execute(any(), any(), any());

        ScheduleJob subject = subject();
        Assertions.assertTrue(subject.runExecution(job));
        Assertions.assertTrue(subject.runExecution(job));

        verify(executorService, times(1)).execute(any(), eq(stepId.toString()), any());
        Assertions.assertEquals(JobStatus.rejected, approvalStep.getStatus());
        Assertions.assertEquals(JobStatus.notExecuted, applyStep.getStatus());
    }

    @Test
    public void rejectedJobNotWaitingOnAnApprovalStepDoesNotExecuteRemainingSteps() throws Exception {
        Job job = job(JobStatus.rejected);
        Step applyStep = addApplyStep(job);
        Flow flow = new Flow();
        flow.setType(FlowType.terraformApply.name());

        stubRejectedTeardown(job);
        doReturn(flow).when(tclService).getNextFlow(job);

        Assertions.assertTrue(subject().runExecution(job));

        verify(executorService, never()).execute(any(), any(), any());
        Assertions.assertEquals(JobStatus.notExecuted, job.getStep().get(0).getStatus());
        Assertions.assertEquals(JobStatus.notExecuted, applyStep.getStatus());
    }

    @Test
    public void cancelledAndFailedJobsStillFailUnfinishedSteps() {
        for (JobStatus status : List.of(JobStatus.cancelled, JobStatus.failed)) {
            Job job = job(status);
            Step applyStep = addApplyStep(job);
            stubRejectedTeardown(job);

            Assertions.assertTrue(subject().runExecution(job));

            Assertions.assertEquals(JobStatus.failed, job.getStep().get(0).getStatus(), status.name());
            Assertions.assertEquals(JobStatus.failed, applyStep.getStatus(), status.name());
        }
    }

    @Test
    public void orphanedJobWithNullWorkspaceIsCancelledAndDescheduled() {
        Job job = job(JobStatus.pending);
        job.setWorkspace(null);
        Step step = new Step();
        step.setStatus(JobStatus.pending);
        doReturn(job).when(jobRepository).save(job);
        doReturn(List.of(step)).when(stepRepository).findByJobId(job.getId());
        doReturn(step).when(stepRepository).save(any());

        Assertions.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.cancelled, job.getStatus());
        Assertions.assertEquals(JobStatus.cancelled, step.getStatus());
        verify(jobRepository, times(1)).save(job);
        verify(stepRepository, times(1)).save(step);
    }

    @Test
    public void completedStepDuringDispatchFailureReconcilesAtomicallyWithoutOverwritingJob() throws Exception {
        Job staleJob = job(JobStatus.pending);
        staleJob.setPlanChanges(true);
        staleJob.setOutput("Step 300 completed\n");

        Step liveCompletedStep = new Step();
        liveCompletedStep.setId(stepId);
        liveCompletedStep.setName("Custom Scripts");
        liveCompletedStep.setStatus(JobStatus.completed);

        Job liveJob = job(JobStatus.pending);
        liveJob.setId(staleJob.getId());
        liveJob.setWorkspace(staleJob.getWorkspace());
        liveJob.setOrganization(staleJob.getOrganization());
        liveJob.setPlanChanges(true);
        liveJob.setOutput("Step 300 completed\nStep 400 completed\n");

        Flow flow = new Flow();
        flow.setType(FlowType.customScripts.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository).findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doAnswer(inv -> inv.getArgument(0)).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).doReturn(null).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        // Simulate atomic CAS rejecting failDispatched (0 rows) because stepId already completed in DB.
        doReturn(0).when(jobRepository).failDispatched(eq(staleJob.getId()), eq(stepId), any());
        doThrow(new ExecutionException("Read timed out", null)).when(executorService).execute(any(), any(), any());
        doReturn(Optional.of(liveCompletedStep)).when(stepRepository).findById(stepId);
        doReturn(Optional.of(liveJob)).when(jobRepository).findById(staleJob.getId());
        doReturn(new io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult(
                staleJob.getId(), JobStatus.pending,
                io.terrakube.api.plugin.scheduler.reconciliation.DerivedOutcome.COMPLETED,
                JobStatus.completed,
                io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult.ReconciliationDisposition.APPLIED,
                List.of())).when(jobReconciliationService).reconcile(staleJob.getId(), false);
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());
        doReturn(Collections.emptyList()).when(globalVarRepository).findByOrganization(any());
        doReturn(Optional.empty()).when(variableRepository).findByWorkspace(any());

        Assertions.assertTrue(subject().runExecution(staleJob));
        org.mockito.Mockito.verifyNoInteractions(outcomes);

        Assertions.assertEquals(JobStatus.completed, staleJob.getStatus());
        Assertions.assertEquals("Custom Scripts", liveCompletedStep.getName());
        verify(jobRepository, never()).save(any());
        verify(stepRepository, never()).save(any());
        verify(workspaceRepository, times(1)).updateLastJobStatus(any(), any(), any());
        verify(gitLabWebhookService, times(1)).sendCommitStatus(liveJob, JobStatus.completed, null);
    }

    @Test
    public void runningStepDuringDispatchFailurePreservesRunningStateWithoutFailing() throws Exception {
        Job staleJob = job(JobStatus.pending);
        staleJob.setPlanChanges(true);

        Step liveRunningStep = new Step();
        liveRunningStep.setId(stepId);
        liveRunningStep.setStatus(JobStatus.running);

        Job liveJob = job(JobStatus.running);
        liveJob.setId(staleJob.getId());

        Flow flow = new Flow();
        flow.setType(FlowType.terraformApply.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository).findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(staleJob).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doThrow(new ExecutorUnavailableException("read timeout", null, true))
                .when(executorService).execute(any(), any(), any());
        doReturn(Optional.of(liveRunningStep)).when(stepRepository).findById(stepId);
        doReturn(Optional.of(liveJob)).when(jobRepository).findById(staleJob.getId());

        Assertions.assertTrue(subject().runExecution(staleJob));

        Assertions.assertEquals(JobStatus.running, staleJob.getStatus());
        verify(jobRepository, never()).save(any());
        verify(stepRepository, never()).save(any());
        verify(gitLabWebhookService, never()).sendCommitStatus(any(), any(), any());
    }

    @Test
    public void errorJobAtStepSkipsStepRenameCleanlyWhenStepRowMissing() throws Exception {
        Job job = job(JobStatus.pending);
        job.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformPlan.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository).findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(job).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doReturn(Optional.empty()).when(stepRepository).findById(stepId);
        doReturn(Collections.emptyList()).when(stepRepository).findByJobId(anyInt());
        doThrow(new ExecutionException("Boom!", null)).when(executorService).execute(any(), any(), any());
        doNothing().when(gitLabWebhookService).sendCommitStatus(any(), any(), any());

        Assertions.assertTrue(subject().runExecution(job));

        Assertions.assertEquals(JobStatus.failed, job.getStatus());
        verify(stepRepository, never()).getReferenceById(any());
        verify(stepRepository, never()).save(any());
    }

    @Test
    public void reconcileProgressedDispatchNeverRecursesIntoSameStepWhenStepMissingOrStillPending() throws Exception {
        Job staleJob = job(JobStatus.pending);
        staleJob.setPlanChanges(true);

        Step stillPendingStep = new Step();
        stillPendingStep.setId(stepId);
        stillPendingStep.setStatus(JobStatus.pending);

        Job livePendingJob = job(JobStatus.pending);
        livePendingJob.setId(staleJob.getId());
        livePendingJob.setPlanChanges(true);

        Flow flow = new Flow();
        flow.setType(FlowType.terraformApply.name());

        doReturn(false).when(tclService).isTemplatePlanOnly(any());
        doReturn(Optional.of(Collections.emptyList()))
                .when(jobRepository).findByWorkspaceAndStatusNotInAndIdLessThan(any(Workspace.class), anyList(), anyInt());
        doReturn(staleJob).when(tclService).initJobConfiguration(any(Job.class));
        doReturn(flow).when(tclService).getNextFlow(any());
        doReturn(stepId.toString()).when(tclService).getCurrentStepId(any());
        doReturn(1).when(workspaceRepository).updateLastJobStatus(any(), any(), any());
        doNothing().when(executorService).execute(any(), any(), any());
        // CAS rejects markDispatched (0 rows) while liveJob is still pending and liveStep is missing or pending.
        doReturn(0).when(jobRepository).markDispatched(eq(staleJob.getId()), eq(stepId), any());
        doReturn(Optional.of(stillPendingStep)).when(stepRepository).findById(stepId);
        doReturn(Optional.of(livePendingJob)).when(jobRepository).findById(staleJob.getId());

        Assertions.assertTrue(subject().runExecution(staleJob));

        // Must execute once and bail out without recursing into executorService.execute a second time.
        verify(executorService, times(1)).execute(any(), eq(stepId.toString()), any());
    }

    @Test
    void expiredPullOwnerRemainsUnderRunnerOrOperatorControl() {
        Job job = job(JobStatus.running);
        job.setCreatedDate(DateUtils.addDays(new Date(), -1));
        var scheduler = subject();
        var pull = mock(io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(scheduler, "pull", pull);
        doReturn(true).when(pull).owns(job.getId());
        Assertions.assertFalse(scheduler.runExecution(job));
        verify(pull).owns(job.getId());
        Assertions.assertEquals(JobStatus.running, job.getStatus());
    }
}
