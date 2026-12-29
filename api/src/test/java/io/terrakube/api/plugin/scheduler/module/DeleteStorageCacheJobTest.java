package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.common.storage.ModuleArchivePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DeleteStorageCacheJobTest {

    @Test
    void aJobWithoutAVersionStillDeletesTheWholeModule() throws Exception {
        StorageTypeService storage = mock(StorageTypeService.class);
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(DeleteStorageCacheJob.class)
                .usingJobData("moduleOrganization", "org").usingJobData("moduleName", "mod")
                .usingJobData("moduleProvider", "prov").build());

        new DeleteStorageCacheJob(storage, mock(ModuleVersionRepository.class)).execute(context);

        verify(storage).deleteModuleStorage("org", "mod", "prov");
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"moved", "back", "deleted"})
    void aLateRunKeepsTheArchivesOfACommitTheTagIsBackAt(String tag) throws Exception {
        String oldCommit = "0123456789abcdef0123456789abcdef01234567";
        ModuleVersion row = new ModuleVersion();
        row.setId(UUID.randomUUID());
        row.setVersion("1.0.0");
        row.setCommit(tag.equals("back") ? oldCommit : "fedcba9876543210fedcba9876543210fedcba98");
        ModuleVersionRepository versions = mock(ModuleVersionRepository.class);
        when(versions.findById(row.getId())).thenReturn(tag.equals("deleted") ? Optional.empty() : Optional.of(row));
        String archives = ModuleArchivePath.ofCommit("1.0.0", row.getId().toString(), oldCommit);
        StorageTypeService storage = mock(StorageTypeService.class);
        Scheduler scheduler = mock(Scheduler.class);
        Trigger trigger = TriggerBuilder.newTrigger().withIdentity("cleanup").build();
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getTrigger()).thenReturn(trigger);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(DeleteStorageCacheJob.class)
                .usingJobData("versionOrganization", "org").usingJobData("versionModule", "mod")
                .usingJobData("versionProvider", "prov").usingJobData("version", "1.0.0")
                .usingJobData("versionId", row.getId().toString()).usingJobData("versionArchives", archives).build());

        new DeleteStorageCacheJob(storage, versions).execute(context);

        verify(storage, times(tag.equals("back") ? 0 : 1)).deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", archives);
        verify(scheduler).unscheduleJob(trigger.getKey());
    }
}
