package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.vcs.OAuthRecoverySweep;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Slf4j
@Component
public class OAuthRecoveryScheduler {
    static final JobKey JOB = JobKey.jobKey("TerrakubeV2_VcsOAuthRecovery");
    static final TriggerKey TRIGGER = TriggerKey.triggerKey(JOB.getName());

    private final Scheduler scheduler;
    private final boolean enabled;

    @Value("${io.terrakube.vcs.recovery.rollout:}")
    String rollout = "";
    @Value("${io.terrakube.vcs.recovery.pod:}")
    String pod = "";
    Path approval = Path.of("/var/run/terrakube-rollout/approved");
    private Thread waiter;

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
        if (rollout.isEmpty()) {
            install();
        } else if (!scheduler.checkExists(TRIGGER)) {
            // ConfigMap projection is asynchronous. Stop watching once any replica registers.
            waiter = Thread.startVirtualThread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        if (scheduler.checkExists(TRIGGER)) return;
                        if (approved()) {
                            install();
                            return;
                        }
                    } catch (IOException | SchedulerException e) {
                        log.warn("Waiting for VCS rollout approval", e);
                    }
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
        }
    }

    @PreDestroy
    void stop() {
        if (waiter != null) waiter.interrupt();
    }

    boolean approved() throws IOException {
        if (pod.isBlank() || !Files.isRegularFile(approval)) return false;
        var lines = Files.readAllLines(approval);
        return lines.size() > 1 && rollout.equals(lines.getFirst()) && lines.subList(1, lines.size()).contains(pod);
    }

    private void install() throws SchedulerException {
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
