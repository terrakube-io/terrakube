package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService.HookState;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryCalculator;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryDecision;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryMetrics;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.inactive.InactiveJobsProperties;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.workspace.WorkspaceJobStatusService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.DispatchRetryableException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutionException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.DispatchNotClaimedException;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorUnavailableException;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.scheduler.job.tcl.model.ScheduleTemplate;
import io.terrakube.api.plugin.scheduler.reconciliation.JobReconciliationService;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationResult;
import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.softdelete.SoftDeleteService;
import io.terrakube.api.plugin.variable.IncompleteVariableException;
import io.terrakube.api.plugin.variable.InvalidVariableCategoryException;
import io.terrakube.api.plugin.variable.WorkspaceVariableValidationService;
import io.terrakube.api.plugin.vcs.PrCommentService;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.repository.*;
import io.terrakube.api.rs.globalvar.Globalvar;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import io.terrakube.api.rs.workspace.schedule.Schedule;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.LazyInitializationException;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static io.terrakube.api.plugin.scheduler.ScheduleJobService.PREFIX_JOB_CONTEXT;

// @DisallowConcurrentExecution only stops Quartz from running the SAME JobDetail key concurrently
// with itself. It gives no protection across DIFFERENT JobDetails for the same job id - and
// ScheduleJobService.createJobContextNow mints a brand-new, uniquely-suffixed JobDetail on every
// call (used by JobManageHook on every job update, plus ScheduleJobService.wakeQueueHead,
// which ExecutorAvailabilityListener also uses), so a job's long-lived 30s recurring trigger can easily
// overlap one or more of these one-shot triggers. The Redis execution lock (ExecutionLease) in
// runExecution is what actually guarantees only one worker processes a given job id at a time.
@DisallowConcurrentExecution
@AllArgsConstructor
@Component
@Getter
@Setter
@Slf4j
public class ScheduleJob implements org.quartz.Job {
    private final ScheduleRepository scheduleRepository;
    private final TemplateRepository templateRepository;

    public static final String JOB_ID = "jobId";
    private final GitLabWebhookService gitLabWebhookService;

    // Guarantees only one worker (in this pod or any other replica) processes a given job id at a
    // time - held via withExecutionLock for the entire duration of doRunExecution, not just around
    // a single write. A second overlapping firing that reaches this after the first has already
    // dispatched and moved on would otherwise redo status checks, VCS notifications, PR comments
    // and history cleanup against stale state, and - since a step is only marked queue/running
    // after the fact - could re-dispatch a terraform apply against an already-changed state.
    // doRunExecution runs with no single transaction wrapping it (see execute()) - every write it
    // makes is its own already-committed Spring Data JPA call by the time it returns, so by the
    // time this lock releases, everything doRunExecution wrote is already durably visible to
    // whichever worker acquires the lock next. The lock is owned by a token, extended every
    // EXECUTION_LOCK_RENEW_INTERVAL while the work runs and released only by that token (see
    // ExecutionLease), so a slow run cannot lose it to another worker and an expired holder cannot
    // delete its successor's. The TTL only has to outlive a few missed renewals: an orphaned lock
    // (e.g. a pod crash mid-run) still self-heals well before the next 30s retry needs it.
    private static final Duration EXECUTION_LOCK_TTL = Duration.ofSeconds(90);
    private static final Duration EXECUTION_LOCK_RENEW_INTERVAL = Duration.ofSeconds(30);
    private static final Duration REJECTION_HOOK_WAIT = Duration.ofMinutes(5);
    // How long a step stays claimed after it was handed to an executor. Longer than the lock on
    // purpose: it is what stops a second worker submitting the same step once the lock is gone.
    private static final Duration DISPATCH_CLAIM_TTL = Duration.ofMinutes(5);

    JobRepository jobRepository;
    private final JobOutcomeMetrics outcomes;

    StepRepository stepRepository;
    TclService tclService;
    ExecutorService executorService;

    WorkspaceRepository workspaceRepository;

    SoftDeleteService softDeleteService;

    ScheduleJobService scheduleJobService;

    RedisTemplate<String, Object> redisTemplate;

    GitHubWebhookService gitHubWebhookService;
    AzDevOpsWebhookService azDevOpsWebhookService;
    PrCommentService prCommentService;
    GlobalVarRepository globalVarRepository;
    VariableRepository variableRepository;
    WorkspaceVariableValidationService workspaceVariableValidationService;
    PolicyApprovalGuard policyApprovalGuard;
    // Real job status transitions happen here via plain jobRepository.save(), never through an
    // Elide JSON:API/GraphQL request - JobNotificationHook (an Elide LifeCycleHook) never sees
    // them. Every save below that follows a job.setStatus(...) call is followed by a call to
    // this so status-change notifications actually fire for real runs, not just for a job
    // updated via a direct API PATCH.
    JobNotificationTrigger jobNotificationTrigger;
    WorkspaceJobStatusService workspaceJobStatusService;

    // Shared routine that reconciles a job with no remaining executable step to its real terminal
    // status (see reconcileOutOfSteps). ReconciliationProperties gates the guarded FIFO-admission
    // queries used by isNextInDispatchOrder and ScheduleJobService.wakeQueueHead.
    JobReconciliationService jobReconciliationService;
    ReconciliationProperties reconciliationProperties;

    // Bounded dispatch-retry budget for pre-submission dispatch failures (issues #3665/#3666).
    // See dispatchStepOrDefer.
    DispatchRetryProperties dispatchRetryProperties;
    DispatchRetryCalculator dispatchRetryCalculator;
    DispatchRetryMetrics dispatchRetryMetrics;

    // Limit for runs that stay open too long, and the follow-up (workspace status, live update,
    // notification) a status change made here needs because it does not go through Elide. See #3727.
    InactiveJobsProperties inactiveJobsProperties;
    JobStatusChangeService jobStatusChangeService;
    @Qualifier("executionLockRenewalScheduler")
    TaskScheduler executionLockRenewalScheduler;

    @Override
    public void execute(JobExecutionContext jobExecutionContext) throws JobExecutionException {
        int jobId = jobExecutionContext.getJobDetail().getJobDataMap().getInt(JOB_ID);
        if (jobExecutionContext.getJobDetail().getJobDataMap().containsKey(ScheduleJobService.QUEUE_HEAD_WAKE)) {
            // Before the lock: this run reads the queue as it is now, so a signal from here on must
            // be able to wake the job again, even if this run loses the lock to another worker.
            scheduleJobService.onQueueHeadWakeStarted(jobId);
        }
        withExecutionLock(jobId, () -> {
            // findById() (not getReferenceById()) issues a real SELECT immediately, so job -
            // along with workspace/organization/vcs, all plain @ManyToOne with no fetch override
            // and therefore JPA-default EAGER - is fully materialized here, in the one place this
            // method still needs an open Hibernate session. Everything doRunExecution reads off
            // job afterwards is safe even once this repository call's own transaction has closed.
            // An empty result is not an error here - see below.
            Optional<Job> existingJob = jobRepository.findById(jobId);
            if (existingJob.isEmpty()) {
                // The Job row no longer exists - deleted (or soft-deleted, which the entity's
                // @SQLRestriction makes equally invisible) after this trigger was scheduled,
                // typically by KEEP_JOB_HISTORY pruning racing this job's own terminal-status
                // cleanup tick under load. The trigger can never succeed and would otherwise
                // refire forever, so remove it by id (the entity is gone; only the id is usable).
                log.warn("Job {} no longer exists (deleted after scheduling, e.g. KEEP_JOB_HISTORY pruning); removing orphaned job context", jobId);
                removeJobContext(jobId, jobExecutionContext);
                return true;
            }
            Job job = existingJob.get();

            boolean shouldDeschedule;
            try {
                // No transaction wraps this call - see the execution lock comment above and
                // this class's top-of-file comment for why that's safe for the execution lock's
                // invariant. Repository writes doRunExecution (or something it calls) makes now
                // run and commit at their own transaction boundaries.
                shouldDeschedule = doRunExecution(job);
            } catch (LazyInitializationException e) {
                // Safety net: doRunExecution's own extensive test suite (ScheduleJobTest) mocks
                // every repository, so it cannot catch a real Hibernate lazy-loading regression -
                // if some association gets touched here that isn't one of the eagerly-fetched ones
                // findById() already materialized (or the job.getStep() collection this class's
                // errorJobAtStep fixed the one known touch-point for), fail this attempt safely
                // instead of letting a confusing unhandled exception surface. The existing 30s
                // recurring trigger retries it.
                log.error("Job {} hit a lazy-loading error outside its expected transaction "
                        + "boundary, will retry: {}", jobId, e.getMessage(), e);
                return false;
            }

            if (shouldDeschedule) {
                redisTemplate.delete(String.valueOf(job.getId()));
                removeJobContext(job.getId(), jobExecutionContext);
            }
            return shouldDeschedule;
        });
    }

    // Testing entry point: exercises doRunExecution's business logic directly against mocks, so
    // it holds the same execution lock as execute() but without a real Spring transaction - there
    // is no persistence context in these tests for one to commit.
    protected boolean runExecution(Job job) {
        return withExecutionLock(job.getId(), () -> doRunExecution(job));
    }

    private boolean withExecutionLock(int jobId, BooleanSupplier work) {
        Optional<ExecutionLease> acquired = ExecutionLease.acquire(redisTemplate, jobId, EXECUTION_LOCK_TTL, DISPATCH_CLAIM_TTL);
        if (acquired.isEmpty()) {
            log.info("Job {} is already being processed by another worker, skipping this run", jobId);
            return false;
        }
        ExecutionLease lease = acquired.get();
        // The work below can legitimately outlast the TTL (credential preparation, a slow executor
        // answer). Keep extending the lock while this worker owns it, so it can only expire if the
        // worker is gone or Redis is down, and then the lease is marked lost and nothing dispatches.
        ScheduledFuture<?> renewal = executionLockRenewalScheduler.scheduleAtFixedRate(lease::renew,
                Instant.now().plus(EXECUTION_LOCK_RENEW_INTERVAL), EXECUTION_LOCK_RENEW_INTERVAL);
        ExecutionLeaseContext.bind(lease);
        try {
            return work.getAsBoolean();
        } finally {
            ExecutionLeaseContext.clear();
            renewal.cancel(false);
            lease.release();
        }
    }

    private void saveTerminalStatus(Job job, JobStatus status) {
        JobStatus before = job.getStatus();
        job.setStatus(status);
        jobRepository.save(job);
        outcomes.afterWrite(job, before);
    }

    private boolean doRunExecution(Job job) {
        boolean complete;
        try {
            complete = doRunExecution(job, true);
        } catch (RuntimeException failure) {
            try {
                restoreTerminalRetry(job);
            } catch (RuntimeException retryFailure) {
                failure.addSuppressed(retryFailure);
            }
            throw failure;
        }
        if (!complete) restoreTerminalRetry(job);
        return complete;
    }

    // A status-change trigger is consumed even when a lease or database failure
    // defers terminal processing. Reconciliation only recreates nonterminal jobs.
    private void restoreTerminalRetry(Job job) {
        if (job.getStatus() != null && job.getStatus().isTerminal()
                && job.getWorkspace() != null && usesPullAgent(job)) {
            scheduleJobService.ensureTerminalRetry(job);
        }
    }

    private boolean usesPullAgent(Job job) {
        Agent agent = ExecutionSettings.agent(job.getWorkspace());
        return agent != null && agent.getDispatchMode() == Agent.DispatchMode.PULL;
    }


    private final io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService pull;

    private boolean doRunExecution(Job job, boolean refreshWorkspace) {
        int jobId = job.getId();
        Optional<InactiveJobsProperties.Expiry> expired = inactiveJobsProperties.expiryOf(job, new Date(System.currentTimeMillis()), jobRepository);
        if (expired.isPresent()) {
            if (pull != null && pull.owns(job.getId())) return false;
            InactiveJobsProperties.Expiry expiry = expired.get();
            log.error("Job {} is past its limit, closing it as {}: {}", jobId, expiry.finalStatus(), expiry.reason());
            try {
                JobStatus before = job.getStatus();
                expiry.applyTo(job);
                jobRepository.save(job);
                outcomes.afterWrite(job, before);
                // Steps first: the failure summary in the notification is read from the step that failed.
                updateJobStepsWithStatus(job.getId(), expiry.finalStatus());
                jobStatusChangeService.afterStatusChanged(job);
                log.warn("Deleting Job Context {} from Quartz", PREFIX_JOB_CONTEXT + job.getId());
                updateJobStatusOnVcs(job, expiry.finalStatus());
            } catch (Exception e) {
                log.error(e.getMessage());
            }
            log.warn("Closing Job");
            return true;
        }

        if (job.getWorkspace() == null) {
            log.warn("Workspace does not exist anymore, cancelling job {}", jobId);
            try {
                saveTerminalStatus(job, JobStatus.cancelled);
                updateJobStepsWithStatus(job.getId(), JobStatus.cancelled);
            } catch (Exception e) {
                log.error("Failed to cancel orphaned job {}: {}", jobId, e.getMessage(), e);
            }
            return true;
        }

        if (pull != null && pull.holds(job.getWorkspace().getId().toString())) return false;

        // The apply job created for a "terrakube apply" PR comment locks the workspace itself
        // (see WebhookService.handlePrCommentCommand) to keep other jobs out while it runs. Without
        // isOwnPrApplyLock() exempting that same job, this guard would block it from ever progressing,
        // so the workspace would stay locked forever since only postPrCommentIfNeeded() unlocks it.
        if (job.getWorkspace().isLocked() && !isOwnPrApplyLock(job)) {
            // debug, not warn: this repeats every 30s per job for as long as the lock is held and the job
            // no longer holds up the FIFO queue; terrakube.scheduler.executor.queue.locked.skipped counts it.
            log.debug("Job {}, Workspace {} is locked. It must be unlocked before Terrakube can execute it.", jobId,
                    job.getWorkspace().getName());
            return false;
        }

        log.info("Checking Job {} Status {}", job.getId(), job.getStatus());
        log.info("Checking previous jobs....");

        boolean canProceed;
        if (tclService.isTemplatePlanOnly(job.getTemplateReference()) && !tclService.isCliTemplate(job.getTemplateReference())) {
            log.info("Job {} is plan-only (bypassQueue), checking for active apply/destroy", jobId);
            canProceed = !isActiveApplyOrDestroyRunning(job.getWorkspace(), job.getId());
            if (!canProceed) {
                log.info("Job {} waiting for active apply/destroy to complete", jobId);
            }
        } else {
            Optional<List<Job>> previousJobs = jobRepository.findByWorkspaceAndStatusNotInAndIdLessThan(
                    job.getWorkspace(),
                    Arrays.asList(JobStatus.failed, JobStatus.completed, JobStatus.rejected, JobStatus.cancelled, JobStatus.noChanges),
                    job.getId()
            );
            canProceed = !previousJobs.isPresent() || previousJobs.get().isEmpty();
            if (!canProceed) {
                log.warn("Job {} is waiting for previous jobs to be completed...", jobId);
            }
        }

        boolean deschedule = false;
        if (canProceed) {

            JobStatus before = job.getStatus();
            switch (before) {
                case pending:
                    if (!job.isPlanChanges()) {
                         throw new AssertionError(String.format("Expected pending job %d to have plan changes", jobId));
                    }
                    log.info("Executing pending job {}", jobId);
                    // Creating the first steps can return another instance. A fast executor can
                    // advance it again during dispatch, so carry the final status back to this tick.
                    Job configured = tclService.initJobConfiguration(job);
                    deschedule = executePendingJob(configured);
                    job.setStatus(configured.getStatus());
                    break;
                case approved:
                    deschedule = executeApprovedJobs(job);
                    break;
                case running:
                    log.info("Job {} running", job.getId());
                    break;
                case completed:
                    deschedule = true;
                    updateJobStepsWithStatus(job.getId(), JobStatus.notExecuted);
                    updateJobStatusOnVcs(job, JobStatus.completed);
                    postPrCommentIfNeeded(job);
                    deleteOldJobs(job);
                    break;
                case cancelled:
                case failed:
                case rejected:
                    if (job.getStatus().equals(JobStatus.rejected)) {
                        if (!finishRejection(job)) return false;
                    } else {
                        updateJobStepsWithStatus(job.getId(), JobStatus.failed);
                    }
                    updateJobStatusOnVcs(job, JobStatus.failed);
                    postPrCommentIfNeeded(job);
                    deschedule = true;
                    deleteOldJobs(job);
                    break;
                default:
                    log.info("Job {} Status {}", job.getId(), job.getStatus());
                    break;
            }
            // The writer of an approval wait already refreshed the workspace, either here
            // in executePendingJob or in JobManageHook for a fast executor's policy result.
            boolean enteredApproval = before != JobStatus.waitingApproval && job.getStatus() == JobStatus.waitingApproval;
            if (refreshWorkspace && !enteredApproval) {
                updateWorkspaceStatus(job);
            }
        }
        return deschedule;
    }

    private void deleteOldJobs(Job job) {
        AtomicInteger keepHistory = new AtomicInteger();
        keepHistory.set(0);
        AtomicBoolean softDelete = new AtomicBoolean(false);

        Optional<List<Globalvar>> globalsList = Optional.ofNullable(globalVarRepository.findByOrganization(job.getOrganization()));
        globalsList.ifPresent(variableList -> variableList.forEach(variable -> {
            if (variable.getKey().equals("KEEP_JOB_HISTORY") && variable.getCategory() == Category.ENV) {
                keepHistory.set(Integer.parseInt(variable.getValue()));
            }
            if (variable.getKey().equals("KEEP_JOB_HISTORY_SOFT_DELETE") && variable.getCategory() == Category.ENV) {
                softDelete.set(Boolean.parseBoolean(variable.getValue()));
            }
        }));

        Optional<List<Variable>> variables = variableRepository.findByWorkspace(job.getWorkspace());
        variables.ifPresent(variableList -> variableList.forEach(variable -> {
            if (variable.getKey().equals("KEEP_JOB_HISTORY") && variable.getCategory() == Category.ENV) {
                keepHistory.set(Integer.parseInt(variable.getValue()));
            }
            if (variable.getKey().equals("KEEP_JOB_HISTORY_SOFT_DELETE") && variable.getCategory() == Category.ENV) {
                softDelete.set(Boolean.parseBoolean(variable.getValue()));
            }
        }));

        if (keepHistory.get() > 0) {
            log.info("Keeping history of {} jobs (softDelete={})", keepHistory, softDelete.get());
            Optional<List<Job>> previousJobs = jobRepository.findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(
                    job.getWorkspace(),
                    Arrays.asList(JobStatus.failed, JobStatus.completed, JobStatus.rejected, JobStatus.cancelled, JobStatus.noChanges),
                    job.getId()
            );
            if (previousJobs.isPresent()) {
                for (int i = 0; i < previousJobs.get().size(); i++) {
                    if (i >= keepHistory.get()) {
                        Job previousJob = previousJobs.get().get(i);
                        // Remove the job's Quartz context BEFORE the row disappears (hard delete)
                        // or becomes invisible to Hibernate (soft delete + @SQLRestriction): a
                        // surviving trigger whose row is gone throws EntityNotFoundException on
                        // every fire and can never clean itself up. Under load this race is
                        // common - the pruned job's own terminal-status tick (which normally
                        // removes the context) may not have run yet. Already-removed contexts
                        // make this a harmless no-op; a scheduler hiccup must not abort pruning.
                        try {
                            scheduleJobService.deleteJobContext(previousJob.getId());
                        } catch (Exception e) {
                            log.warn("Could not remove job context for pruned job {}: {}", previousJob.getId(), e.getMessage());
                        }
                        if (softDelete.get()) {
                            log.info("Soft deleting Job {} with Status {}", previousJob.getId(), previousJob.getStatus());
                            previousJob.setDeleted(true);
                            jobRepository.save(previousJob);
                        } else {
                            log.info("Deleting Job {} with Status {}", previousJob.getId(), previousJob.getStatus());
                            stepRepository.deleteAll(stepRepository.findByJobId(previousJob.getId()));
                            jobRepository.delete(previousJob);
                        }
                    }
                }
            }
        } else {
            log.info("Keeping history for {}", job.getWorkspace().getName());
        }
    }

    private void updateWorkspaceStatus(Job job) {
        workspaceJobStatusService.refresh(job);
    }

    // Returns whether the job's Quartz trigger should be descheduled. False keeps it alive so
    // the existing 30s retrigger (JOB_CONTEXT_INTERVAL) retries once an executor is free, instead
    // of failing the job just because the whole pool was busy at this particular attempt.
    private boolean executePendingJob(Job job) {
        if (job.getStatus().equals(JobStatus.failed)) {
            workspaceJobStatusService.refresh(job);
            return true;
        }
        if (failJobIfWorkspaceVariablesAreIncomplete(job)) {
            return true;
        }

        if (isDispatchDeferred(job)) return false;
        Optional<Flow> flow;
        try {
            flow = Optional.ofNullable(tclService.getNextFlow(job));
        } catch (TclService.ImportTokenException e) {
            return handleImportFailure(job, e);
        }
        if (flow.isPresent()) {
            log.info("Execute command: {} \n {}", flow.get().getType(), flow.get().getCommands());
            String stepId = tclService.getCurrentStepId(job);
            FlowType tempFlowType = FlowType.valueOf(flow.get().getType());
            switch (tempFlowType) {
                case terraformPlanDestroy:
                case terraformPlan:
                case terraformApply:
                case terraformDestroy:
                case customScripts:
                case policyEvaluation:
                    return dispatchStepOrDefer(job, stepId, flow.get());
                case approval:
                    // Auto-apply skips the approval, not the policy: a violation that has not been
                    // overridden keeps the job waiting, as it would for a person who approves.
                    Optional<String> blockingReason = job.isAutoApply() ? policyApprovalGuard.blockingReason(job) : Optional.empty();
                    if (blockingReason.isPresent()) {
                        log.warn("Job {} is not auto-approved: {}", job.getId(), blockingReason.get());
                    }
                    if (!job.isAutoApply() || blockingReason.isPresent()) {
                        job.setStatus(JobStatus.waitingApproval);
                        job.setApprovalTeam(flow.get().getTeam());
                        jobRepository.save(job);
                        jobNotificationTrigger.notifyStatusChanged(job);
                        prCommentService.postPlanAwaitingApproval(job);
                        // Publish only the wait saved here, including during nested dispatch recovery.
                        // Subscribers reload the workspace as soon as the event arrives.
                        updateWorkspaceStatus(job);
                        jobStatusChangeService.publishStatus(job);
                        log.info("Waiting Approval for Job {} Step Id {}", job.getId(), stepId);
                    } else {
                        log.info("Auto Approving is enabled for Job {} Step Id {}", job.getId(), stepId);
                        return executeApprovedJobs(job);
                    }
                    break;
                case disableWorkspace:
                    log.warn("Disable workspace {} updating status to COMPLETED", job.getId());
                    saveTerminalStatus(job, JobStatus.completed);
                    jobNotificationTrigger.notifyStatusChanged(job);
                    log.warn("Disable workspace scheduler for {} {}", job.getWorkspace().getId(), job.getWorkspace().getName());
                    softDeleteService.disableWorkspaceSchedules(job.getWorkspace());
                    log.warn("Update workspace deleted to true");
                    Workspace workspace = job.getWorkspace();
                    workspace.setDeleted(true);
                    String deletedName = "DELETED_" + UUID.randomUUID();
                    workspace.setName(deletedName);
                    workspaceRepository.markDeletedAndRename(workspace.getId(), deletedName);
                    softDeleteService.syncSharedWebhookOfDeletedWorkspace(workspace);
                    break;
                case scheduleTemplates:
                    log.info("Creating new schedules for this workspace");
                    if (setupScheduler(job, flow.get())) {
                        log.info("Schedule completed successfully");

                        Step step = stepRepository.getReferenceById(UUID.fromString(stepId));
                        step.setStatus(JobStatus.completed);
                        log.info("Updating Step {} to completed", stepId);
                        stepRepository.save(step);

                        log.info("Updating Job {} to pending to continue execution", stepId);
                        job.setStatus(JobStatus.pending);
                        jobRepository.save(job);
                        jobNotificationTrigger.notifyStatusChanged(job);
                    } else {
                        saveTerminalStatus(job, JobStatus.failed);
                        jobNotificationTrigger.notifyStatusChanged(job);
                    }
                    break;
                case yamlError:
                    log.error("Terrakube Template error, please verify the template definition");
                    saveTerminalStatus(job, JobStatus.failed);
                    jobNotificationTrigger.notifyStatusChanged(job);
                    updateJobStepsWithStatus(job.getId(), JobStatus.failed);
                    updateJobStatusOnVcs(job, JobStatus.unknown);
                    break;
                default:
                    log.error("FlowType not supported");
                    break;
            }
        } else {
            return reconcileOutOfSteps(job);
        }
        return true;
    }

    private boolean setupScheduler(Job job, Flow flow) {
        boolean success = true;
        for (ScheduleTemplate scheduleTemplate : flow.getTemplates()) {
            Template template = templateRepository.getByOrganizationNameAndName(job.getOrganization().getName(), scheduleTemplate.getName());

            if (template != null) {
                Schedule schedule = new Schedule();
                schedule.setWorkspace(job.getWorkspace());
                schedule.setCron(scheduleTemplate.getSchedule());
                schedule.setEnabled(true);
                schedule.setCreatedBy(job.getCreatedBy());
                schedule.setCreatedDate(job.getCreatedDate());
                schedule.setTemplateReference(template.getId().toString());
                schedule.setDescription("Schedule from Job " + job.getId());

                schedule = scheduleRepository.save(schedule);

                try {
                    scheduleJobService.createJobTrigger(schedule.getCron(), schedule.getId().toString());
                } catch (ParseException | SchedulerException e) {
                    log.error(e.getMessage());
                    success = false;
                }
            } else {
                log.error("Unable to find template with name {} in organization {}", scheduleTemplate.getName(), job.getOrganization().getName());
                success = false;
                break;
            }

        }

        return success;
    }

    // A job that has run out of executable steps (getNextFlow returned nothing) is handed to the
    // shared reconciliation routine, which derives the real terminal status from the persisted
    // step outcomes - completed, or noChanges/failed/cancelled if the steps say so - instead of
    // this path's old blind "mark completed". The routine owns the status transition, the
    // status-change event, the workspace last-run status and Quartz trigger removal (idempotently,
    // safely across API replicas). This method only re-applies the VCS-status / PR-comment /
    // job-history-prune tail that completeJob and the failed switch arm used to run; the routine
    // deliberately skips those so a stale job the 30s sweep reconciles doesn't emit a bogus VCS
    // push. Returns whether the Quartz trigger should be removed now.
    private boolean reconcileOutOfSteps(Job job) {
        ReconciliationResult result = jobReconciliationService.reconcile(job.getId(), false);
        switch (result.disposition()) {
            case APPLIED:
                // Align this method's detached copy with the just-committed status so the
                // read-only side effects below (which inspect job.getStatus()) see the truth.
                job.setStatus(result.targetStatus());
                applyTerminalSideEffects(job, result.targetStatus());
                return true;
            case ALREADY_TERMINAL:
                return true;
            default:
                // HELD_ANOMALY / SKIPPED_HAS_WORK / RACE: keep the existing 30s trigger so the
                // state is retried; the guarded admission query keeps this job from blocking
                // others in the meantime.
                return false;
        }
    }

    private void applyTerminalSideEffects(Job job, JobStatus target) {
        if (target == JobStatus.completed) {
            updateJobStatusOnVcs(job, JobStatus.completed);
        } else {
            updateJobStatusOnVcs(job, JobStatus.failed);
        }
        postPrCommentIfNeeded(job);
        deleteOldJobs(job);
    }

    // Shared by executePendingJob and executeApprovedJobs (which previously duplicated this
    // dispatch block verbatim). Returns whether the job's Quartz trigger should be descheduled:
    // true on a dispatch that reached a terminal outcome (queued successfully, or failed for
    // good - either classified terminal or the dispatch-retry budget exhausted); false to keep
    // the existing 30s trigger alive so a deferred/retryable condition is retried later.
    private boolean dispatchStepOrDefer(Job job, String stepId, Flow flow) {
        boolean poolBypass = false;
        if (!isNextInDispatchOrder(job, stepId)) {
            // The queue is the order in which jobs get a slot of the shared executor pool. A run on an
            // ephemeral Kubernetes Job never takes one, so an older job waiting for a busy pool must not
            // hold it back. This is only a guess made from the job's variables: ExecutorService asks the
            // gate again if the step turns out to need the pool after all.
            if (!isEphemeralCandidate(job, stepId, flow)) {
                log.info("Job {} Step {} is not yet the oldest job waiting for the executor pool, will retry",
                        job.getId(), stepId);
                return false;
            }
            log.info("Job {} Step {} does not need the shared executor pool, dispatching it ahead of older queued jobs",
                    job.getId(), stepId);
            poolBypass = true;
        }
        try {
            if (poolBypass) {
                executorService.execute(job, stepId, flow, () -> isNextInDispatchOrder(job, stepId));
            } else {
                executorService.execute(job, stepId, flow);
            }
            return onDispatchSucceeded(job, stepId, !poolBypass);
        } catch (DispatchNotClaimedException e) {
            log.info("Job {} Step {} was not dispatched, will retry: {}", job.getId(), stepId, e.getMessage());
            return false;
        } catch (ExecutorUnavailableException e) {
            if (e.mayHaveBeenAccepted()) {
                Optional<Boolean> recovered = reconcileProgressedDispatch(job, stepId, false);
                if (recovered.isPresent()) {
                    return recovered.get();
                }
            }
            log.warn("No executor available for Job {} Step {} (mayHaveBeenAccepted={}), will retry: {}",
                    job.getId(), stepId, e.mayHaveBeenAccepted(), e.getMessage());
            scheduleJobService.onExecutorUnavailable(job.getId(), e.targetUnreachable());
            return false;
        } catch (DispatchRetryableException e) {
            return onDispatchFailedRetryable(job, stepId, e);
        } catch (ExecutionException e) {
            return errorJobAtStep(job, stepId, e);
        }
    }

    // Reconciles from authoritative DB state when an atomic post-dispatch CAS (markDispatched /
    // failDispatched) matched 0 rows, or when an ambiguous post-send timeout occurred while this
    // worker held ExecutionLease (causing JobManageHook's trigger to skip).
    private Optional<Boolean> reconcileProgressedDispatch(Job job, String stepId, boolean casRejected) {
        Job liveJob = jobRepository.findById(job.getId()).orElse(null);
        if (liveJob != null && liveJob.getStatus() == JobStatus.cancelled) {
            job.setStatus(JobStatus.cancelled);
            log.warn("Job {} was cancelled while it was being dispatched, keeping it cancelled", job.getId());
            updateJobStepsWithStatus(job.getId(), JobStatus.cancelled);
            return Optional.of(true);
        }
        Step liveStep = findStep(stepId);
        boolean stepProgressed = liveStep != null && liveStep.getStatus() != null && liveStep.getStatus() != JobStatus.pending;
        boolean jobMoved = liveJob != null && liveJob.getStatus() != null
                && liveJob.getStatus() != JobStatus.pending && liveJob.getStatus() != JobStatus.approved;
        if (!casRejected && !stepProgressed && !jobMoved) {
            return Optional.empty();
        }
        scheduleJobService.wakeQueueHead();
        if (liveJob != null && liveJob.getStatus() != null) {
            job.setStatus(liveJob.getStatus());
        }
        if (liveJob == null || !isStepTerminal(liveStep)
                || job.getStatus() == JobStatus.running || job.getStatus() == JobStatus.queue) {
            log.info("Job {} Step {} is already in flight after dispatch (jobStatus={}, stepStatus={}), leaving live state as is",
                    job.getId(), stepId, job.getStatus(), liveStep != null ? liveStep.getStatus() : null);
            return Optional.of(true);
        }
        log.warn("Job {} Step {} already finished in database (jobStatus={}, stepStatus={}) during dispatch; advancing from live state",
                job.getId(), stepId, liveJob.getStatus(), liveStep.getStatus());
        if (liveJob.getStatus() == JobStatus.waitingApproval || liveJob.getStatus() == JobStatus.noChanges) {
            return Optional.of(true);
        }
        // Safe from same-step recursion: liveStep is strictly terminal (!= pending) here, whereas
        // TclService.getPendingSteps only selects steps with status == pending.
        boolean deschedule = liveJob.getStatus() == JobStatus.pending && !liveJob.isPlanChanges()
                ? reconcileOutOfSteps(liveJob)
                : doRunExecution(liveJob, false);
        job.setStatus(liveJob.getStatus());
        return Optional.of(deschedule);
    }

    private static boolean isStepTerminal(Step step) {
        return step != null && step.getStatus() != null
                && step.getStatus() != JobStatus.pending
                && step.getStatus() != JobStatus.queue
                && step.getStatus() != JobStatus.running;
    }

    private Step findStep(String stepId) {
        try {
            return stepRepository.findById(UUID.fromString(stepId)).orElse(null);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private boolean isDispatchDeferred(Job job) {
        if (!dispatchRetryProperties.isEnabled()) {
            return false;
        }
        Date nextRetryAt = job.getDispatchNextRetryAt();
        return nextRetryAt != null && nextRetryAt.after(new Date());
    }

    // wakeQueueHead is false for a run that went past the FIFO gate without a pool slot: it neither was the
    // head of the queue nor frees anything, so waking the head again would only repeat its dispatch attempt.
    private boolean onDispatchSucceeded(Job job, String stepId, boolean wakeQueueHead) {
        // Atomic CAS on (jobId, stepId): transitions to queue only while the job is still
        // pending/approved AND stepId is still pending. If cancelled or already progressed on
        // the executor, markDispatched matches 0 rows and reconcileProgressedDispatch recovers.
        Date now = new Date();
        if (jobRepository.markDispatched(job.getId(), UUID.fromString(stepId), now) == 0) {
            return reconcileProgressedDispatch(job, stepId, true).orElse(true);
        }
        job.setStatus(JobStatus.queue);
        // Dispatch finally succeeded - the update above also cleared stale backoff bookkeeping
        // (attempt count and first-failure-at are left as a historical record of how many attempts
        // it took) so run details don't keep showing an old error once the job is actually running.
        job.setDispatchNextRetryAt(null);
        job.setDispatchLastError(null);
        job.setUpdatedDate(now);
        jobNotificationTrigger.notifyStatusChanged(job);
        if (wakeQueueHead) {
            scheduleJobService.onDispatched(job.getId());
        }
        return true;
    }

    // Returns false (keep the 30s trigger alive) while the retry budget still has room; true
    // (deschedule, job failed) once it's exhausted. Never shares state with
    // ExecutorUnavailableException's handling above - plain executor-capacity exhaustion must
    // stay an unbounded wait, not consume this budget.
    private boolean onDispatchFailedRetryable(Job job, String stepId, DispatchRetryableException e) {
        if (!dispatchRetryProperties.isEnabled()) {
            return errorJobAtStep(job, stepId, e);
        }
        Date now = new Date();
        DispatchRetryDecision decision = dispatchRetryCalculator.decide(job, now, e.getRetryAfter());
        dispatchRetryMetrics.failureClassified("retryable");
        if (decision.exhausted()) {
            dispatchRetryMetrics.budgetExhausted();
            log.warn("Job {} Step {} exhausted its dispatch-retry budget ({} attempts), failing: {}", job.getId(),
                    stepId, decision.newFailureCount(), e.getMessage());
            return errorJobAtStep(job, stepId, e);
        }
        job.setDispatchFailureCount(decision.newFailureCount());
        job.setDispatchFirstFailureAt(decision.firstFailureAt());
        job.setDispatchLastAttemptAt(now);
        job.setDispatchNextRetryAt(decision.nextRetryAt());
        job.setDispatchLastError(e.getMessage());
        jobRepository.save(job);
        dispatchRetryMetrics.retryScheduled();
        log.warn("Job {} Step {} dispatch failed (attempt {}), will retry at {}: {}", job.getId(), stepId,
                decision.newFailureCount(), decision.nextRetryAt(), e.getMessage());
        return false;
    }

    // Fails closed like isNextInDispatchOrder: when the variables cannot be read the job waits its turn.
    private boolean isEphemeralCandidate(Job job, String stepId, Flow flow) {
        try {
            return executorService.isEphemeralCandidate(job, flow);
        } catch (DataAccessException e) {
            log.warn("Could not tell whether Job {} Step {} needs the shared executor pool, will retry: {}",
                    job.getId(), stepId, e.getMessage());
            return false;
        }
    }

    // Fails closed: if we can't determine dispatch order, treat it the same as losing the race
    // rather than risking a newer job jumping ahead of an older one.
    private boolean isNextInDispatchOrder(Job job, String stepId) {
        try {
            boolean admissionGuard = reconciliationProperties.isAdmissionGuardEnabled();
            boolean deferralGuard = dispatchRetryProperties.isAdmissionDeferralActive(admissionGuard);
            boolean perTarget = reconciliationProperties.isPerTargetFifoEnabled();
            return deferralGuard
                    ? jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(job.getId(), perTarget)
                    : admissionGuard
                        ? jobRepository.isJobNextInDispatchOrderExecutable(job.getId(), perTarget)
                        : jobRepository.isJobNextInDispatchOrder(job.getId(), perTarget);
        } catch (DataAccessException e) {
            log.warn("Could not determine dispatch order for Job {} Step {}, will retry: {}", job.getId(), stepId, e.getMessage());
            return false;
        }
    }

    private boolean handleImportFailure(Job job, TclService.ImportTokenException e) {
        ExecutionException failure = ExecutionException.fromOAuth(e.getCause());
        return failure instanceof DispatchRetryableException retryable
                ? onDispatchFailedRetryable(job, e.stepId, retryable)
                : errorJobAtStep(job, e.stepId, failure);
    }

    private boolean errorJobAtStep(Job job, String stepId, ExecutionException e) {
        UUID stepUuid = UUID.fromString(stepId);
        if (jobRepository.failDispatched(job.getId(), stepUuid, new Date()) == 0) {
            return reconcileProgressedDispatch(job, stepId, true).orElse(true);
        }
        outcomes.afterWrite(job.getVia(), JobStatus.failed);
        List<Step> jobSteps = stepRepository.findByJobId(job.getId());
        String logMessage = String.format(
            "Error when sending context to executor marking job %s as failed, step count %s",
            job.getId(),
            jobSteps.size()
        );
        log.error(logMessage, e);
        job.setStatus(JobStatus.failed);
        jobNotificationTrigger.notifyStatusChanged(job);
        Step step = findStep(stepId);
        if (step != null && step.getStatus() == JobStatus.pending) {
            String diagnostic = e.getDiagnostic().message();
            step.setDispatchError(diagnostic);
            step.setName(diagnostic);
            try {
                stepRepository.save(step);
            } catch (RuntimeException ex) {
                log.warn("Could not save dispatch diagnostic for job {} step {}", job.getId(), stepId, ex);
            }
        }
        updateJobStepsWithStatus(job.getId(), JobStatus.failed);
        updateJobStatusOnVcs(job, JobStatus.unknown);
        return true;
    }

    // Takes the raw job id, not the entity: the orphaned-trigger path (see execute) calls this
    // precisely when the Job row no longer exists, so a Job parameter would itself throw.
    private void removeJobContext(int jobId, JobExecutionContext jobExecutionContext) {
        try {
            Boolean triggerByStatusChange = jobExecutionContext.getJobDetail().getJobDataMap().getBooleanFromString("isTriggerFromStatusChange");
            if (!triggerByStatusChange.booleanValue()) {
                log.info("Deleting Schedule Job Context {}, InstanceId {}", PREFIX_JOB_CONTEXT + jobId, jobExecutionContext.getFireInstanceId());
                jobExecutionContext.getScheduler().deleteJob(new JobKey(PREFIX_JOB_CONTEXT + jobId));
            } else {
                String jobIdentity = jobExecutionContext.getJobDetail().getJobDataMap().getString("identity");
                jobExecutionContext.getScheduler().deleteJob(new JobKey(jobIdentity));
            }
        } catch (SchedulerException e) {
            log.error(e.getMessage());
        }
    }

    // Returns whether the job's Quartz trigger should be descheduled; see executePendingJob.
    private boolean executeApprovedJobs(Job job) {
        job = tclService.initJobConfiguration(job);
        if (failJobIfWorkspaceVariablesAreIncomplete(job)) {
            return true;
        }
        if (isDispatchDeferred(job)) return false;
        Optional<Flow> flow;
        try {
            flow = Optional.ofNullable(tclService.getNextFlow(job));
        } catch (TclService.ImportTokenException e) {
            return handleImportFailure(job, e);
        }
        if (flow.isPresent()) {
            log.info("Execute command: {} \n {}", flow.get().getType(), flow.get().getCommands());
            String stepId = tclService.getCurrentStepId(job);
            job.setApprovalTeam("");
            jobRepository.save(job);
            return dispatchStepOrDefer(job, stepId, flow.get());
        }
        // No next flow: the approved job has consumed every executable step. Historically this
        // path just "return true"-ed, leaving the job stuck in 'approved' forever while the
        // reconciliation sweep endlessly recreated its trigger and blocked the FIFO queue.
        return reconcileOutOfSteps(job);
    }

    // Keep the job terminal while the approval hook waits for pull capacity. Only the
    // scheduler trigger and pending approval step survive a deferred submission.
    private boolean finishRejection(Job job) {
        String approvalStepId = null;
        try {
            Flow flow = tclService.getNextFlow(job);
            if (flow != null && FlowType.approval.name().equals(flow.getType())) {
                approvalStepId = tclService.getCurrentStepId(job);
                if (flow.getOnReject() != null && !flow.getOnReject().isEmpty()
                        && !dispatchRejection(job, approvalStepId, flow)) return false;
            }
        } catch (Exception e) {
            // Only pull dispatch has durable assignment state to check on retry.
            // Push rejection hooks are best effort and must still close the remaining steps.
            if (e instanceof org.springframework.dao.DataAccessException unavailable && usesPullAgent(job)) {
                throw unavailable;
            }
            log.error("Failed to execute onReject commands for job {}: {}", job.getId(), e.getMessage());
        }
        closeStepsOfRejectedJob(job.getId(), approvalStepId, false);
        return true;
    }

    private boolean dispatchRejection(Job job, String step, Flow flow) throws ExecutionException {
        boolean polling = usesPullAgent(job);
        if (polling) {
            // The executor can mark this approval rejected before Quartz wakes again.
            // Do not let the next pending approval become a second rejection hook.
            closeStepsOfRejectedJob(job.getId(), step, true);
            HookState state = pull.rejectionHook(step);
            if (state != HookState.UNCLAIMED) return state == HookState.DONE;
            var rejectedAt = job.getUpdatedDate() != null ? job.getUpdatedDate() : job.getCreatedDate();
            if (rejectedAt == null || rejectedAt.toInstant().plus(REJECTION_HOOK_WAIT).isBefore(Instant.now())) {
                log.warn("No pull runner accepted onReject for job {} step {} before timeout", job.getId(), step);
                return true;
            }
        }
        flow.setCommands(flow.getOnReject());
        try {
            executorService.execute(job, step, flow);
            return true;
        } catch (DispatchNotClaimedException deferred) {
            if (polling) return false;
            throw deferred;
        }
    }

    private void closeStepsOfRejectedJob(int jobId, String approvalStepId, boolean keepApproval) {
        for (Step step : stepRepository.findByJobId(jobId)) {
            if (step.getStatus().equals(JobStatus.pending) || step.getStatus().equals(JobStatus.running)) {
                boolean discarded = step.getId().toString().equals(approvalStepId);
                if (discarded && keepApproval) continue;
                step.setStatus(discarded ? JobStatus.rejected : JobStatus.notExecuted);
                stepRepository.save(step);
            }
        }
    }

    private void updateJobStepsWithStatus(int jobId, JobStatus jobStatus) {
        log.warn("Cancelling pending steps");
        for (Step step : stepRepository.findByJobId(jobId)) {
            if (step.getStatus().equals(JobStatus.pending) || step.getStatus().equals(JobStatus.running)) {
                step.setStatus(jobStatus);
                stepRepository.save(step);
            }
        }
    }

    private boolean failJobIfWorkspaceVariablesAreIncomplete(Job job) {
        try {
            workspaceVariableValidationService.validateWorkspaceVariables(job.getWorkspace());
            return false;
        } catch (InvalidVariableCategoryException exception) {
            String failureMessage = workspaceVariableValidationService.buildInvalidCategoryMessage(job.getWorkspace());
            log.warn("Failing job {} because of variables with no category", job.getId(), exception);
            failJobWithVariableValidationError(job, failureMessage, WorkspaceVariableValidationService.INVALID_CATEGORY_STEP_NAME);
            return true;
        } catch (IncompleteVariableException exception) {
            String failureMessage = workspaceVariableValidationService.buildIncompleteVariableMessage(job.getWorkspace());
            log.warn("Failing job {} because of incomplete variables", job.getId(), exception);
            failJobWithVariableValidationError(job, failureMessage, WorkspaceVariableValidationService.INCOMPLETE_VARIABLE_STEP_NAME);
            return true;
        }
    }

    private void failJobWithVariableValidationError(Job job, String failureMessage, String stepName) {
        JobStatus before = job.getStatus();
        job.setStatus(JobStatus.failed);
        job.setOutput(failureMessage);
        jobRepository.save(job);
        outcomes.afterWrite(job, before);
        jobNotificationTrigger.notifyStatusChanged(job);

        try {
            String stepId = tclService.getCurrentStepId(job);
            Step step = stepRepository.getReferenceById(UUID.fromString(stepId));
            step.setName(stepName);
            stepRepository.save(step);
        } catch (Exception stepException) {
            log.warn("Unable to update step for job {}", job.getId(), stepException);
        }

        updateJobStepsWithStatus(job.getId(), JobStatus.failed);
        updateJobStatusOnVcs(job, JobStatus.failed);
    }

    /**
     * True when the workspace's current lock is the one this exact job's PR-apply-comment flow
     * created for itself (see WebhookService.handlePrCommentCommand), rather than an unrelated
     * manual or concurrent lock that should still block the job.
     */
    private boolean isOwnPrApplyLock(Job job) {
        return job.isAutoApply() && job.getPrNumber() != null
                && WebhookService.buildPrApplyLockDescription(job.getPrNumber()).equals(job.getWorkspace().getLockDescription());
    }

    private void postPrCommentIfNeeded(Job job) {
        if (job.getPrNumber() == null || job.getPrNumber() == 0) return;

        try {
            prCommentService.acknowledgeCompletion(job);
            // job.isAutoApply() marks the job created by the "terrakube apply" PR comment
            // specifically (see WebhookService.handlePrCommentCommand); tclService.isTemplatePlanOnly()
            // reflects the *template's* nature and can misclassify this job if the workspace's
            // default template isn't recognized as a full apply template.
            if (job.isAutoApply()) {
                prCommentService.postApplyResult(job);
                Workspace workspace = job.getWorkspace();
                workspace.setLocked(false);
                workspace.setLockDescription(null);
                workspaceRepository.updateLockState(workspace.getId(), false, null);
                log.info("Unlocked workspace {} after PR #{} apply completed", workspace.getName(), job.getPrNumber());
            } else {
                prCommentService.postPlanResult(job);
            }
        } catch (Exception e) {
            log.error("Error posting PR comment for job {}: {}", job.getId(), e.getMessage());
        }
    }

    void updateJobStatusOnVcs(Job job, JobStatus jobStatus) {
        if (job.getVia().equals(JobVia.UI.getValue()) || job.getVia().equals(JobVia.CLI.getValue()) || job.getVia().equals(JobVia.SCHEDULE.getValue())
                || JobVia.WORKSPACE_DRIFT.getValue().equals(job.getVia())
                || JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue().equals(job.getVia())) {
            return;
        }

        // Notifying the VCS is a side effect of the job, not part of it: a VCS-side failure
        // (expired token, provider outage, rate limit, missing commit) must never abort the
        // job itself, since callers here include the job-completion path.
        try {
            String runSummary = prCommentService.extractRunSummary(job).orElse(null);
            switch (job.getWorkspace().getVcs().getVcsType()) {
                case GITHUB:
                    gitHubWebhookService.sendCommitStatus(job, jobStatus, runSummary);
                    break;
                case GITLAB:
                    gitLabWebhookService.sendCommitStatus(job, jobStatus, runSummary);
                    break;
                case AZURE_DEVOPS:
                case AZURE_SP_MI:
                    azDevOpsWebhookService.sendCommitStatus(job, jobStatus, runSummary);
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            log.error("Failed to update VCS commit status for job {}: {}", job.getId(), e.getMessage());
        }
    }

    private boolean isActiveApplyOrDestroyRunning(Workspace workspace, int currentJobId) {
        Optional<List<Job>> runningJobs = jobRepository.findByWorkspaceAndStatusInAndIdLessThan(
                workspace, Arrays.asList(JobStatus.running, JobStatus.queue), currentJobId);

        if (!runningJobs.isPresent() || runningJobs.get().isEmpty()) {
            return false;
        }

        for (Job runningJob : runningJobs.get()) {
            Optional<Step> runningStep = stepRepository.findByJobId(runningJob.getId()).stream()
                    .filter(step -> step.getStatus().equals(JobStatus.running) || step.getStatus().equals(JobStatus.queue))
                    .findFirst();

            if (runningStep.isPresent()) {
                String flowType = tclService.getFlowTypeForStep(runningJob, runningStep.get().getStepNumber());
                if (flowType != null && (
                        flowType.equals(FlowType.terraformApply.toString()) ||
                        flowType.equals(FlowType.terraformDestroy.toString()) ||
                        flowType.equals(FlowType.customScripts.toString())
                )) {
                    log.info("Job {} has active apply/destroy/customScripts step running in job {}",
                            currentJobId, runningJob.getId());
                    return true;
                }
            }
        }
        return false;
    }
}
