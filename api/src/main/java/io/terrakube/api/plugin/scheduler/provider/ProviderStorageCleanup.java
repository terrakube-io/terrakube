package io.terrakube.api.plugin.scheduler.provider;

import io.terrakube.api.plugin.storage.StorageTypeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** Schedules {@link DeleteProviderStorageJob} for a hosted provider prefix. Called after a delete commits. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderStorageCleanup {

    private final Scheduler scheduler;

    public void schedule(String keyPrefix) {
        StorageTypeService.requireRegistryPrefix(keyPrefix);
        JobDataMap data = new JobDataMap();
        data.put(DeleteProviderStorageJob.KEY_PREFIX, keyPrefix);
        String id = DeleteProviderStorageJob.JOB_PREFIX + UUID.randomUUID();
        JobDetail job = JobBuilder.newJob(DeleteProviderStorageJob.class)
                .withIdentity(id)
                .withDescription("ProviderDeleteStorage")
                .usingJobData(data)
                .storeDurably(false)
                .build();
        Trigger trigger = TriggerBuilder.newTrigger().withIdentity(id).forJob(job).startNow().build();
        try {
            scheduler.scheduleJob(job, trigger);
            log.info("Scheduled deletion of hosted provider files under {}", keyPrefix);
        } catch (SchedulerException e) {
            // The rows are already gone; the files stay until removed by hand. Logged so an operator can do that.
            log.error("Could not schedule deletion of hosted provider files under {}: {}", keyPrefix, e.getMessage());
        }
    }
}
