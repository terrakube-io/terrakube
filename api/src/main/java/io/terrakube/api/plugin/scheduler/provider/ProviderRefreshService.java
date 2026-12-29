package io.terrakube.api.plugin.scheduler.provider;

import io.terrakube.api.plugin.scheduler.ScheduleServiceBase;
import io.terrakube.api.repository.ProviderRepository;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/** Restore missing refresh triggers on startup, including imports with only some of their platforms. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProviderRefreshService extends ScheduleServiceBase {
    @Getter private final String jobPrefix = "TerrakubeV2_ProviderRefresh_";
    @Getter private final Class<? extends Job> jobClass = ProviderRefreshJob.class;
    @Getter private final String jobType = "ProviderRefresh";
    @Getter private final String jobDataKey = "providerId";
    private final ProviderRepository providers;
    private final Scheduler quartz;

    @EventListener(ApplicationReadyEvent.class)
    public void initProviderRefreshJobs() {
        for (var id : providers.importedProviderIds()) {
            String key = jobPrefix + id;
            try {
                if (quartz.checkExists(TriggerKey.triggerKey(key))) continue;
                // Restore the same interval as ProviderManageHook, leaving existing and paused triggers intact.
                var job = JobBuilder.newJob(jobClass).withIdentity(key).withDescription(id.toString())
                        .usingJobData(jobDataKey, id.toString()).storeDurably().build();
                var trigger = TriggerBuilder.newTrigger().withIdentity(key).forJob(job).startNow()
                        .withSchedule(SimpleScheduleBuilder.repeatSecondlyForever(300)
                                .withMisfireHandlingInstructionFireNow()).build();
                // createTask replaces a durable job, losing its cursor. Reattach a missing trigger instead.
                if (quartz.checkExists(job.getKey())) quartz.scheduleJob(trigger);
                else quartz.scheduleJob(job, trigger);
            } catch (ObjectAlreadyExistsException e) {
                log.debug("Another instance already restored the provider refresh task for {}", id);
            } catch (SchedulerException e) {
                log.error("Failed to restore provider refresh task for {}", id, e);
            }
        }
    }
}
