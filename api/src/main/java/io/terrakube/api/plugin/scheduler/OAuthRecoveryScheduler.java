package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.PersistJobDataAfterExecution;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class OAuthRecoveryScheduler {
    static final JobKey JOB = JobKey.jobKey("TerrakubeV2_VcsOAuthRecovery");
    static final TriggerKey TRIGGER = TriggerKey.triggerKey(JOB.getName());

    private static final String DISPATCHED = "dispatched";

    private final Scheduler scheduler;
    private final boolean enabled;

    public OAuthRecoveryScheduler(Scheduler scheduler,
            @Value("${io.terrakube.vcs.recovery.enabled:true}") boolean enabled) {
        this.scheduler = scheduler;
        this.enabled = enabled;
    }

    @PostConstruct
    public void register() throws SchedulerException {
        if (!enabled) {
            // A persistent trigger survives a restart with recovery disabled.
            scheduler.deleteJob(JOB);
            return;
        }
        if (restoreExistingTrigger()) return;
        var trigger = TriggerBuilder.newTrigger().withIdentity(TRIGGER).forJob(JOB).startNow()
                .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                        .withIntervalInSeconds(15).repeatForever()
                        .withMisfireHandlingInstructionNowWithExistingCount())
                .build();
        try {
            var existing = scheduler.getJobDetail(JOB);
            if (existing == null) {
                scheduler.scheduleJob(JobBuilder.newJob(SweepJob.class).withIdentity(JOB).build(), trigger);
            } else {
                // Keep the persisted dispatch and cleanup markers on an orphaned job.
                if (existing.getJobClass() != SweepJob.class) throw new SchedulerException("Unexpected OAuth job class");
                scheduler.scheduleJob(trigger);
            }
        } catch (ObjectAlreadyExistsException race) {
            if (!restoreExistingTrigger()) throw race;
        }
    }

    private boolean restoreExistingTrigger() throws SchedulerException {
        var trigger = scheduler.getTrigger(TRIGGER);
        if (trigger == null) return false;
        var job = scheduler.getJobDetail(JOB);
        if (!JOB.equals(trigger.getJobKey()) || job == null || job.getJobClass() != SweepJob.class) {
            throw new SchedulerException("Unexpected registration for VCS OAuth recovery");
        }
        // Reset only ERROR. Preserve operator pauses, missed fires and running jobs.
        if (scheduler.getTriggerState(TRIGGER) == Trigger.TriggerState.ERROR) {
            scheduler.resetTriggerFromErrorState(TRIGGER);
        }
        return true;
    }

    static boolean active(Scheduler scheduler) throws SchedulerException {
        var detail = scheduler.getJobDetail(JOB);
        if (detail == null || detail.getJobClass() != SweepJob.class
                || !"true".equals(detail.getJobDataMap().getString(DISPATCHED))) return false;
        var state = scheduler.getTriggerState(TRIGGER);
        return state == Trigger.TriggerState.NORMAL || state == Trigger.TriggerState.BLOCKED;
    }

    // Quartz creates a job instance per firing. The Spring singleton owns the bounded worker pool.
    @PersistJobDataAfterExecution
    @DisallowConcurrentExecution
    @RequiredArgsConstructor
    public static class SweepJob implements Job {
        private final OAuthRecoverySweep sweep;

        @Override
        public void execute(JobExecutionContext context) throws JobExecutionException {
            if (!sweep.scan()) return;
            var data = context.getJobDetail().getJobDataMap();
            if (!data.containsKey(DISPATCHED)) {
                // Commit the switch before a subsequent firing retires the fallback jobs.
                data.put(DISPATCHED, "true");
                return;
            }
            if (data.containsKey("cleaned")) return;
            var scheduler = context.getScheduler();
            try {
                for (JobKey key : scheduler.getJobKeys(GroupMatcher.jobGroupEquals(JOB.getGroup()))) {
                    if (!key.getName().startsWith(ScheduleVcsService.PREFIX)) continue;
                    var detail = scheduler.getJobDetail(key);
                    if (detail != null && detail.getJobClass() == ScheduleVcs.class) {
                        scheduler.deleteJob(key);
                    }
                }
                data.put("cleaned", "true");
                log.info("Completed migration to clustered VCS OAuth recovery");
            } catch (SchedulerException e) {
                // Leave cleaned unset so a later firing resumes after partial deletion.
                throw new JobExecutionException(e);
            }
        }
    }
}
