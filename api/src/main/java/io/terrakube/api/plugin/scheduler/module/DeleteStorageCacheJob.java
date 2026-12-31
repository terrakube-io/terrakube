package io.terrakube.api.plugin.scheduler.module;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Job;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerException;
import org.springframework.stereotype.Component;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.common.storage.ModuleArchivePath;

import java.util.UUID;

@Slf4j
@AllArgsConstructor
@Component
public class DeleteStorageCacheJob implements Job {

    public static final String JOB_PREFIX = "TerrakubeV2_ModuleDeleteStorage_";

    StorageTypeService storageTypeService;
    ModuleVersionRepository moduleVersionRepository;

    @Override
    public void execute(JobExecutionContext jobExecutionContext) throws JobExecutionException {
        if (jobExecutionContext.getJobDetail().getJobDataMap().containsKey("version")) {
            deleteVersion(jobExecutionContext);
            return;
        }
        log.info("Deleting module storage backend data....");
        storageTypeService.deleteModuleStorage(
                jobExecutionContext.getJobDetail().getJobDataMap().getString("moduleOrganization"),
                jobExecutionContext.getJobDetail().getJobDataMap().getString("moduleName"),
                jobExecutionContext.getJobDetail().getJobDataMap().getString("moduleProvider"));
    }

    private void deleteVersion(JobExecutionContext context) throws JobExecutionException {
        JobDataMap data = context.getJobDetail().getJobDataMap();
        try {
            UUID versionId = UUID.fromString(data.getString("versionId"));
            String archives = data.getString("versionArchives");
            if (archives == null || archives.isBlank()) {
                throw new IllegalArgumentException("Missing module archive path");
            }
            var current = moduleVersionRepository.findById(versionId);
            if (current.map(row -> ModuleArchivePath.ofCommit(row.getVersion(), row.getId().toString(), row.getCommit()))
                    .filter(archives::equals).isPresent()) {
                log.info("Keeping the archives of version {} of module {}: its tag is back at their commit",
                        data.getString("version"), data.getString("versionModule"));
            } else {
                // A tag can return to the old commit while storage is deleting it. Keep every commit path
                // until the version row is gone. Only the legacy ZIP has to go when a tag moves.
                storageTypeService.deleteModuleVersionStorage(data.getString("versionOrganization"),
                        data.getString("versionModule"), data.getString("versionProvider"), data.getString("version"),
                        current.isEmpty() ? versionId.toString() : null);
            }
            // The other runs of the trigger are retries. Without a trigger Quartz removes the job too.
            context.getScheduler().unscheduleJob(context.getTrigger().getKey());
        } catch (RuntimeException | SchedulerException e) {
            log.error("Could not delete the archive of version {} of module {}, next try: {}", data.getString("version"),
                    data.getString("versionModule"), context.getNextFireTime(), e);
            throw new JobExecutionException(e);
        }
    }
}
