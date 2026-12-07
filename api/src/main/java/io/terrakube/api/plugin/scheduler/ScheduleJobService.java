package io.terrakube.api.plugin.scheduler;

import java.text.ParseException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.TimeZone;
import java.util.UUID;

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
     */
    public void wakeQueueHead() {
        try {
            boolean admissionGuard = reconciliationProperties.isAdmissionGuardEnabled();
            boolean deferralGuard = dispatchRetryProperties.isAdmissionDeferralActive(admissionGuard);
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

    public void createJobContextNow(Job job) throws SchedulerException {

        String random = UUID.randomUUID().toString();
        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleJob.JOB_ID, job.getId());
        jobDataMap.put("isTriggerFromStatusChange", "true");
        jobDataMap.put("identity", PREFIX_JOB_CONTEXT + job.getId() + "_" + random);

        JobDetail jobDetail = JobBuilder.newJob().ofType(ScheduleJob.class)
                .storeDurably()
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
        deleteWorkspaceDriftTrigger(workspaceId);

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
        scheduler.scheduleJob(jobDetail, trigger);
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