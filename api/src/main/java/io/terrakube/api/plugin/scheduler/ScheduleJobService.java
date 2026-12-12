package io.terrakube.api.plugin.scheduler;

import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;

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
    public static final int JOB_CONTEXT_INTERVAL = 30;
    static final int MAX_QUEUE_HEADS_WOKEN = 50;

    // Queue heads whose executor just refused them (down or full), until their own next 30s tick.
    // Per-target FIFO wakes every queue head on each dispatch and doorbell, so without this a head
    // stuck on a dead executor would redo its whole dispatch preparation (VCS token, variables,
    // dynamic credentials) every time another executor makes progress. Node-local and best effort.
    private final Map<Integer, Long> executorRefusedUntil = new ConcurrentHashMap<>();

    Scheduler scheduler;

    StepRepository stepRepository;

    JobRepository jobRepository;

    // Pick which FIFO query wakeQueueHead uses; the same flags gate ScheduleJob's admission check.
    ReconciliationProperties reconciliationProperties;

    DispatchRetryProperties dispatchRetryProperties;

    PlatformTransactionManager transactionManager;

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
        scheduler.triggerJob(jobDetail.getKey());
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
     * next 30s trigger. Called when capacity frees up (a job was dispatched, an executor signalled)
     * and when a locked workspace is unlocked. Best effort and never throws: the job's own
     * recurring trigger still covers it if this fails, and callers may be post-commit hooks that
     * must not fail an already committed request.
     *
     * <p>With per-target FIFO there is one queue per executor, and the executor doorbell does not
     * say which executor freed up, so this wakes the head of every queue. A head whose executor is
     * still busy just fails its dispatch and keeps waiting.
     */
    public void wakeQueueHead() {
        try {
            boolean admissionGuard = reconciliationProperties.isAdmissionGuardEnabled();
            boolean deferralGuard = dispatchRetryProperties.isAdmissionDeferralActive(admissionGuard);
            if (reconciliationProperties.isPerTargetFifoEnabled()) {
                wakePerTargetQueueHeads(admissionGuard, deferralGuard);
                return;
            }
            Integer nextJobId = deferralGuard
                    ? jobRepository.findNextDispatchableExecutableNotDeferredJobId()
                    : admissionGuard
                        ? jobRepository.findNextDispatchableExecutableJobId()
                        : jobRepository.findNextDispatchableJobId();
            if (nextJobId != null) {
                createJobContextNow(jobRepository.getReferenceById(nextJobId));
            }
        } catch (RuntimeException | SchedulerException e) {
            log.warn("Could not wake the next dispatchable job: {}", e.getMessage());
        }
    }

    private List<Integer> perTargetQueueHeads(boolean admissionGuard, boolean deferralGuard) {
        if (deferralGuard) {
            return jobRepository.findPerTargetQueueHeadExecutableNotDeferredJobIds();
        }
        if (admissionGuard) {
            return jobRepository.findPerTargetQueueHeadExecutableJobIds();
        }
        return jobRepository.findPerTargetQueueHeadJobIds();
    }

    private void wakePerTargetQueueHeads(boolean admissionGuard, boolean deferralGuard) {
        List<Integer> heads = perTargetQueueHeads(admissionGuard, deferralGuard);
        long now = System.currentTimeMillis();
        executorRefusedUntil.values().removeIf(until -> until <= now);
        List<Integer> wakeable = heads.stream().filter(jobId -> !executorRefusedUntil.containsKey(jobId)).toList();
        // A bound for a pathological backlog spread over many executors: the rest still get their 30s tick.
        for (Integer jobId : wakeable.subList(0, Math.min(wakeable.size(), MAX_QUEUE_HEADS_WOKEN))) {
            try {
                createJobContextNow(jobRepository.getReferenceById(jobId));
            } catch (RuntimeException | SchedulerException e) {
                log.warn("Could not wake queue head job {}: {}", jobId, e.getMessage());
            }
        }
    }

    /**
     * Records that the executor of this job refused its dispatch, so {@link #wakeQueueHead} leaves
     * it to its own recurring trigger instead of waking it again right away.
     */
    public void executorUnavailable(int jobId) {
        executorRefusedUntil.put(jobId, System.currentTimeMillis() + JOB_CONTEXT_INTERVAL * 1000L);
    }

    public void createJobContextNow(Job job) throws SchedulerException {

        String random = UUID.randomUUID().toString();
        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJob.JOB_ID, job.getId());
        jobDataMap.put("isTriggerFromStatusChange", "true");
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