package io.terrakube.api.plugin.scheduler.provider;

import io.terrakube.api.plugin.storage.StorageTypeService;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

/**
 * Deletes the stored files of a hosted provider version or provider once the database delete has committed. Runs as
 * a Quartz job so that no storage call happens inside the delete's transaction.
 */
@Slf4j
@AllArgsConstructor
@Component
public class DeleteProviderStorageJob implements Job {

    public static final String JOB_PREFIX = "TerrakubeV2_ProviderDeleteStorage_";
    public static final String KEY_PREFIX = "keyPrefix";

    StorageTypeService storageTypeService;

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        String keyPrefix = context.getJobDetail().getJobDataMap().getString(KEY_PREFIX);
        log.info("Deleting hosted provider files under {}", keyPrefix);
        try {
            storageTypeService.deleteRegistryObjects(keyPrefix);
        } catch (RuntimeException e) {
            log.error("Could not delete hosted provider files under {}: {}", keyPrefix, e.getMessage(), e);
            throw new JobExecutionException(e, false);
        }
    }
}
