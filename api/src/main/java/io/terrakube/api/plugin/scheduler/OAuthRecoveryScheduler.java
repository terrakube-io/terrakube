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
        // A new replica must not reset a running cluster's schedule or discard a missed fire.
        if (scheduler.checkExists(TRIGGER)) {
            return;
        }
        var job = JobBuilder.newJob(SweepJob.class).withIdentity(JOB).build();
        var trigger = TriggerBuilder.newTrigger().withIdentity(TRIGGER).forJob(job).startNow()
                .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                        .withIntervalInSeconds(15).repeatForever()
                        .withMisfireHandlingInstructionNowWithExistingCount())
                .build();
        try {
            scheduler.scheduleJob(job, trigger);
        } catch (ObjectAlreadyExistsException race) {
            // Concurrent starts can both observe an empty store. Only accept the same registration.
            var existing = scheduler.getTrigger(TRIGGER);
            if (existing == null || !JOB.equals(existing.getJobKey())) {
                throw race;
            }
        }
    }

    static boolean active(Scheduler scheduler) throws SchedulerException {
        var detail = scheduler.getJobDetail(JOB);
        if (detail == null || detail.getJobClass() != SweepJob.class
                || !"true".equals(detail.getJobDataMap().getString("dispatched"))) return false;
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
            if (!data.containsKey("dispatched")) {
                // Commit the switch before a subsequent firing retires the fallback jobs.
                data.put("dispatched", "true");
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
