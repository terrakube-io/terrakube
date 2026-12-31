package io.terrakube.api.plugin.scheduler;

import java.text.ParseException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import io.terrakube.api.plugin.scheduler.drift.WorkspaceDriftCustomTriggerJob;

import org.quartz.CronExpression;
import org.quartz.CronScheduleBuilder;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.terrakube.api.plugin.scheduler.dispatchretry.DispatchRetryProperties;
import io.terrakube.api.plugin.scheduler.reconciliation.ReconciliationProperties;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@AllArgsConstructor
@Slf4j
@Service
public class ScheduleJobService {

    public static final String PREFIX_JOB = "TerrakubeV2_Trigger_";
    public static final String PREFIX_JOB_CONTEXT = "TerrakubeV2_Job_";
    public static final String PREFIX_WORKSPACE_DRIFT = "TerrakubeV2_WorkspaceDrift_";
    public static final int JOB_CONTEXT_INTERVAL = 30;
    static final int MAX_QUEUE_HEADS_WOKEN = 50;
    // Marks the one-shot runs started by wakeQueueHead, so ScheduleJob clears their pending wake.
    public static final String QUEUE_HEAD_WAKE = "queueHeadWake";

    Scheduler scheduler;

    StepRepository stepRepository;

    JobRepository jobRepository;

    // Pick which FIFO query wakeQueueHead uses; the same flags gate ScheduleJob's admission check.
    ReconciliationProperties reconciliationProperties;

    DispatchRetryProperties dispatchRetryProperties;

    PlatformTransactionManager transactionManager;

    QueueWakeSignals queueWakeSignals;

    // Where the next wake of more than MAX_QUEUE_HEADS_WOKEN queue heads starts, so each gets its turn.
    private final AtomicInteger queueHeadRotation = new AtomicInteger();

    public void createJobTrigger(String cronExpression, String triggerId) throws ParseException, SchedulerException {

        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJobTrigger.TRIGGER_ID, triggerId);

        JobDetail jobDetail = JobBuilder.newJob().ofType(ScheduleJobTrigger.class)
                .storeDurably()
                .setJobData(jobDataMap)
                .withIdentity(PREFIX_JOB + triggerId)
                .withDescription(triggerId)
                .build();

        Trigger trigger = TriggerBuilder.newTrigger()
                .startNow()
                .forJob(jobDetail)
                .withIdentity(PREFIX_JOB + triggerId)
                .withDescription(triggerId)
                .withSchedule(CronScheduleBuilder.cronSchedule(new CronExpression(cronExpression)))
                .build();

        log.info("Create Schedule Job Trigger {}", jobDetail.getKey());
        scheduler.scheduleJob(jobDetail, trigger);
    }

    public void createJobContext(Job job) throws ParseException, SchedulerException {
        scheduleRecurring(job);
        scheduler.triggerJob(new JobKey(PREFIX_JOB_CONTEXT + job.getId()));
    }

    // A status-change wake is one-shot and reconciliation excludes terminal jobs.
    // Restore only the periodic trigger, without immediately firing a second wake.
    public void ensureRejectionRetry(Job job) {
        try {
            if (!scheduler.checkExists(new JobKey(PREFIX_JOB_CONTEXT + job.getId()))) {
                scheduleRecurring(job);
            }
        } catch (org.quartz.ObjectAlreadyExistsException concurrent) {
            log.debug("Recurring context for rejected job {} already restored", job.getId(), concurrent);
        } catch (SchedulerException failure) {
            throw new IllegalStateException("Could not schedule rejection retry for job " + job.getId(), failure);
        }
    }

    private void scheduleRecurring(Job job) throws SchedulerException {

        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJob.JOB_ID, job.getId());

        JobDetail jobDetail = JobBuilder.newJob().ofType(ScheduleJob.class)
                .storeDurably()
                .setJobData(jobDataMap)
                .withIdentity(PREFIX_JOB_CONTEXT + job.getId())
                .withDescription(String.valueOf(job.getId()))
                .build();

        Trigger trigger = TriggerBuilder.newTrigger()
                .forJob(jobDetail)
                .withIdentity(PREFIX_JOB_CONTEXT + job.getId())
                .withDescription(String.valueOf(job.getId()))
                .withSchedule(SimpleScheduleBuilder.simpleSchedule().withIntervalInSeconds(JOB_CONTEXT_INTERVAL).repeatForever())
                .startAt(Date.from(Instant.now().plusSeconds(JOB_CONTEXT_INTERVAL)))
                .build();

        log.info("Create Job Context {}", jobDetail.getKey());

        scheduler.scheduleJob(jobDetail, trigger);
    }

    public void createJobContextAfterCommit(Job job) throws ParseException, SchedulerException {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            createJobContext(job);
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Cannot schedule a job after commit without transaction synchronization");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    transaction.executeWithoutResult(status -> {
                        try {
                            createJobContext(job);
                        } catch (ParseException | SchedulerException exception) {
                            throw new IllegalStateException("Could not schedule job " + job.getId(), exception);
                        }
                    });
                } catch (RuntimeException exception) {
                    log.error("Job {} committed but its Quartz context could not be created; reconciliation can retry",
                            job.getId(), exception);
                }
            }
        });
    }

    /**
     * Immediately wakes the job at the front of the FIFO dispatch queue instead of waiting for its
     * next 30s trigger. Called when capacity frees up (an executor signalled) and when a locked
     * workspace is unlocked. Best effort and never throws: the job's own recurring trigger still
     * covers it if this fails, and callers may be post-commit hooks that must not fail an already
     * committed request.
     *
     * <p>With per-target FIFO there is one queue per executor, and the executor doorbell does not
     * say which executor freed up (an executor does not know which agent or organization it serves),
     * so this wakes the head of every queue, except the queues of executors that did not answer their
     * last dispatch (see {@link QueueWakeSignals}). A head whose executor is still busy just fails
     * its dispatch and keeps waiting.
     */
    public void wakeAgent(String agentId) {
        wakeQueueHeads("agent:" + agentId);
    }

    public void wakeQueueHead() {
        wakeQueueHeads(null);
    }

    /**
     * A job of this executor target was dispatched: the executor answered, and the next job of the
     * same queue may now be the head. Other queues did not move, so with per-target FIFO only this
     * one is woken.
     */
    public void onDispatched(int jobId) {
        if (!reconciliationProperties.isPerTargetFifoEnabled()) {
            wakeQueueHeads(null);
            return;
        }
        Optional<String> target = executorTarget(jobId);
        if (target.isEmpty()) {
            wakeQueueHeads(null);
            return;
        }
        queueWakeSignals.markReachable(target.get());
        wakeQueueHeads(target.get());
    }

    /**
     * The executor of this job refused or missed its dispatch. Remembers, for every API replica, an
     * executor that did not answer, so that waking queue heads leaves its head to its own trigger
     * until then. Any other refusal changes nothing: an executor that answered 503 is full, not
     * gone, and will ring the doorbell, and an ephemeral run's Kubernetes error says nothing about
     * the persistent executor of the same target.
     */
    public void onExecutorUnavailable(int jobId, boolean targetUnreachable) {
        if (!targetUnreachable || !reconciliationProperties.isPerTargetFifoEnabled()) {
            return;
        }
        executorTarget(jobId).ifPresent(queueWakeSignals::markUnreachable);
    }

    /** A wake started by {@link #wakeQueueHead} is running: the next signal may wake this job again. */
    public void onQueueHeadWakeStarted(int jobId) {
        queueWakeSignals.releaseWake(jobId);
    }

    private Optional<String> executorTarget(int jobId) {
        try {
            return jobRepository.findExecutorTarget(jobId);
        } catch (RuntimeException e) {
            log.warn("Could not read the executor target of job {}: {}", jobId, e.getMessage());
            return Optional.empty();
        }
    }

    // target null wakes every queue.
    private void wakeQueueHeads(String target) {
        try {
            boolean admissionGuard = reconciliationProperties.isAdmissionGuardEnabled();
            boolean deferralGuard = dispatchRetryProperties.isAdmissionDeferralActive(admissionGuard);
            if (reconciliationProperties.isPerTargetFifoEnabled()) {
                wakePerTargetQueueHeads(admissionGuard, deferralGuard, target);
                return;
            }
            Integer nextJobId = deferralGuard
                    ? jobRepository.findNextDispatchableExecutableNotDeferredJobId()
                    : admissionGuard
                        ? jobRepository.findNextDispatchableExecutableJobId()
                        : jobRepository.findNextDispatchableJobId();
            if (nextJobId != null) {
                wakeQueueHeadJob(nextJobId);
            }
        } catch (RuntimeException e) {
            log.warn("Could not wake the next dispatchable job: {}", e.getMessage());
        }
    }

    private void wakePerTargetQueueHeads(boolean admissionGuard, boolean deferralGuard, String target) {
        List<JobRepository.QueueHead> heads = jobRepository.findPerTargetQueueHeads(admissionGuard, deferralGuard);
        if (target != null) {
            heads = heads.stream().filter(head -> target.equals(head.target())).toList();
        }
        Set<String> unreachable = queueWakeSignals.unreachable(heads.stream().map(JobRepository.QueueHead::target).toList());
        List<JobRepository.QueueHead> wakeable = heads.stream().filter(head -> !unreachable.contains(head.target())).toList();
        int count = wakeable.size();
        if (count == 0) {
            return;
        }
        // A bound for a pathological backlog spread over many executors: the rest keep their 30s tick,
        // and the window moves on each time so every queue gets woken in turn.
        int woken = Math.min(count, MAX_QUEUE_HEADS_WOKEN);
        int start = count > MAX_QUEUE_HEADS_WOKEN ? Math.floorMod(queueHeadRotation.getAndAdd(woken), count) : 0;
        for (int i = 0; i < woken; i++) {
            wakeQueueHeadJob(wakeable.get((start + i) % count).jobId());
        }
    }

    private void wakeQueueHeadJob(int jobId) {
        if (!queueWakeSignals.claimWake(jobId)) {
            log.debug("Job {} already has a pending wake", jobId);
            return;
        }
        try {
            createJobContextNow(jobRepository.getReferenceById(jobId), true);
        } catch (RuntimeException | SchedulerException e) {
            queueWakeSignals.releaseWake(jobId);
            log.warn("Could not wake queue head job {}: {}", jobId, e.getMessage());
        }
    }

    public void createJobContextNow(Job job) throws SchedulerException {
        createJobContextNow(job, false);
    }

    private void createJobContextNow(Job job, boolean queueHeadWake) throws SchedulerException {

        String random = UUID.randomUUID().toString();
        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJob.JOB_ID, job.getId());
        jobDataMap.put("isTriggerFromStatusChange", "true");
        if (queueHeadWake) {
            jobDataMap.put(QUEUE_HEAD_WAKE, "true");
        }
        jobDataMap.put("identity", PREFIX_JOB_CONTEXT + job.getId() + "_" + random);

        JobDetail jobDetail = JobBuilder.newJob().ofType(ScheduleJob.class)
                // Not durable: Quartz deletes this one-shot job once its trigger has fired. ScheduleJob
                // removes it itself only when the run deschedules, so a run that has to wait (not the
                // head, executor busy, backoff) would otherwise leave it in QRTZ_JOB_DETAILS for good.
                .storeDurably(false)
                .setJobData(jobDataMap)
                .withIdentity(PREFIX_JOB_CONTEXT + job.getId() + "_" + random)
                .withDescription(String.valueOf(job.getId()))
                .build();

        Trigger trigger = TriggerBuilder.newTrigger()
                .forJob(jobDetail)
                .withIdentity(PREFIX_JOB_CONTEXT + job.getId() + "_" + random)
                .withDescription(String.valueOf(job.getId()))
                .startNow()
                .build();

        log.info("Running Job Context Now: {}, Identity: {}", job.getId(),
                PREFIX_JOB_CONTEXT + job.getId() + "_" + random);
        scheduler.scheduleJob(jobDetail, trigger);
    }

    public void deleteJobTrigger(String triggerId) throws ParseException, SchedulerException {
        log.info("Delete Schedule Job Trigger {}", triggerId);
        scheduler.deleteJob(new JobKey(PREFIX_JOB + triggerId));
    }

    public void createWorkspaceDriftTrigger(String workspaceId, String cronExpression, String timezone)
            throws ParseException, SchedulerException {
        String resolvedZone = (timezone != null && !timezone.isBlank()) ? timezone : "UTC";
        TimeZone tz = TimeZone.getTimeZone(ZoneId.of(resolvedZone));

        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(WorkspaceDriftCustomTriggerJob.WORKSPACE_ID, workspaceId);

        JobDetail jobDetail = JobBuilder.newJob().ofType(WorkspaceDriftCustomTriggerJob.class)
                .storeDurably()
                .setJobData(jobDataMap)
                .withIdentity(PREFIX_WORKSPACE_DRIFT + workspaceId)
                .withDescription("WorkspaceDrift_" + workspaceId)
                .build();

        Trigger trigger = TriggerBuilder.newTrigger()
                .startNow()
                .forJob(jobDetail)
                .withIdentity(PREFIX_WORKSPACE_DRIFT + workspaceId)
                .withDescription("WorkspaceDrift_" + workspaceId)
                .withSchedule(CronScheduleBuilder.cronSchedule(new CronExpression(cronExpression))
                        .inTimeZone(tz)
                        .withMisfireHandlingInstructionDoNothing())
                .build();

        log.info("Create Workspace Drift Trigger {} (tz={})", jobDetail.getKey(), resolvedZone);
        scheduler.scheduleJob(jobDetail, Set.of(trigger), true);
    }

    public void deleteWorkspaceDriftTrigger(String workspaceId) throws SchedulerException {
        JobKey jobKey = new JobKey(PREFIX_WORKSPACE_DRIFT + workspaceId);
        if (scheduler.checkExists(jobKey)) {
            log.info("Delete Workspace Drift Trigger {}", jobKey);
            scheduler.deleteJob(jobKey);
        }
    }

    @Transactional
    public void deleteJobContext(int jobId) throws ParseException, SchedulerException {
        log.info("Delete Job Context {}", jobId);
        scheduler.deleteJob(new JobKey(PREFIX_JOB_CONTEXT + jobId));
        for (Step step : stepRepository.findByJobId(jobId)) {
            if (step.getStatus().equals(JobStatus.pending) || step.getStatus().equals(JobStatus.running)) {
                step.setStatus(JobStatus.cancelled);
                stepRepository.save(step);
            }
        }
    }

}