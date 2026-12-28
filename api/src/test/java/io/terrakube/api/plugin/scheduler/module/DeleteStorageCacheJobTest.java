package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.plugin.storage.StorageTypeService;
import org.junit.jupiter.api.Test;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;

import static org.mockito.Mockito.mock;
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

        new DeleteStorageCacheJob(storage).execute(context);

        verify(storage).deleteModuleStorage("org", "mod", "prov");
        verifyNoMoreInteractions(storage);
    }
}
