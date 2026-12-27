package io.terrakube.api.plugin.binary;

import io.terrakube.api.repository.JobRepository;
import lombok.extern.slf4j.Slf4j;
import org.quartz.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashSet;

@Component
@Slf4j
@DisallowConcurrentExecution
public class BinaryMaintenanceJob implements Job {
    @Autowired BinaryInventory inventory;
    @Autowired BinaryCacheService cache;
    @Autowired JobRepository jobs;
    @Autowired(required = false) Scheduler scheduler;
    @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean enabled;
    @Value("${io.terrakube.binary-cache.warm-days:30}") int days;
    @Value("${io.terrakube.binary-cache.platforms:linux_amd64}") String platforms;

    @EventListener(ApplicationReadyEvent.class)
    public void schedule() {
        if (!enabled || scheduler == null) return;
        try {
            var job = JobBuilder.newJob(BinaryMaintenanceJob.class).withIdentity("maintenance", "binary-cache")
                    .requestRecovery().build();
            var trigger = TriggerBuilder.newTrigger().withIdentity("hourly", "binary-cache")
                    .withSchedule(SimpleScheduleBuilder.repeatHourlyForever()).startNow().build();
            scheduler.scheduleJob(job, trigger);
        } catch (ObjectAlreadyExistsException alreadyScheduled) {
            // The JDBC scheduler retains the recurring trigger across API restarts.
            try {
                scheduler.triggerJob(JobKey.jobKey("maintenance", "binary-cache"));
            } catch (SchedulerException failure) {
                log.warn("Binary cache startup scan deferred until next maintenance");
            }
        } catch (SchedulerException failure) {
            log.error("Cannot schedule binary cache maintenance");
        }
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        if (!enabled) return;
        try {
            boolean imported;
            try {
                imported = inventory.initialize(cache);
            } catch (RuntimeException failure) {
                log.warn("Binary inventory import failed ({}). Check storage listing access and availability.",
                        failure.getClass().getSimpleName());
                boolean scheduled = false;
                try {
                    scheduleRetry(context);
                    scheduled = true;
                } finally {
                    inventory.importFailed(scheduled);
                }
                return;
            }
            boolean startup = imported || context.getPreviousFireTime() == null || context.isRecovering();
            if (!startup) {
                inventory.scan(cache);
                return;
            }
            if (days <= 0 || !inventory.claimWarmup()) return;
            Date cutoff = Date.from(Instant.now().minus(days, ChronoUnit.DAYS));
            for (int page = 0; ; page++) {
                var rows = jobs.recentBinaries(cutoff, PageRequest.of(page, 100));
                var candidates = new LinkedHashSet<BinaryCacheService.Coordinates>();
                for (Object[] row : rows) {
                    for (String target : platforms.split(",")) {
                        String[] pair = target.trim().split("_");
                        if (pair.length != 2) continue;
                        try {
                            String tool = "terraform".equals(row[0]) ? "terraform" : "tofu";
                            candidates.add(cache.validateAndNormalizeCoordinates(tool, (String) row[1], pair[0], pair[1]));
                        } catch (IllegalArgumentException unresolved) {
                            // The executor will request the concrete version after resolution.
                        }
                    }
                }
                cache.warm(candidates.iterator());
                if (rows.size() < 100) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            log.error("Cache maintenance failed ({})", failure.getClass().getSimpleName());
            throw new JobExecutionException("Unable to complete binary cache maintenance");
        }
    }

    private void scheduleRetry(JobExecutionContext context) throws SchedulerException {
        JobKey job = context.getJobDetail().getKey();
        // Startup and hourly triggers share this non-concurrent job. Keep just one pending retry.
        for (Trigger trigger : scheduler.getTriggersOfJob(job)) {
            if ("inventory-retry".equals(trigger.getKey().getGroup()) && trigger.getNextFireTime() != null) return;
        }
        JobDataMap data = context.getMergedJobDataMap();
        int previous = data.containsKey("retrySeconds") ? data.getInt("retrySeconds") : 0;
        int delay = previous == 0 ? 30 : Math.min(300, previous * 2);
        scheduler.scheduleJob(TriggerBuilder.newTrigger().forJob(job)
                .withIdentity(context.getFireInstanceId(), "inventory-retry")
                .usingJobData("retrySeconds", delay)
                .startAt(Date.from(Instant.now().plusSeconds(delay))).build());
        log.info("Retrying binary inventory import in {} seconds", delay);
    }
}
