package io.terrakube.api.plugin.binary;

import io.terrakube.api.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.quartz.JobExecutionContext;
import org.springframework.data.domain.PageRequest;

import java.util.Date;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class BinaryMaintenanceJobTest {
    @Test void oneStartupScanUsesRecentResolvedVersionsAndAllowedPlatforms() throws Exception {
        BinaryMaintenanceJob task = new BinaryMaintenanceJob();
        task.inventory = mock(BinaryInventory.class);
        task.cache = mock(BinaryCacheService.class);
        task.jobs = mock(JobRepository.class);
        task.days = 30;
        task.platforms = "linux_amd64,linux_arm64";
        task.enabled = true;
        var context = mock(JobExecutionContext.class);
        when(task.inventory.claimWarmup()).thenReturn(true, false);
        when(task.jobs.recentBinaries(any(),eq(PageRequest.of(0,100)))).thenReturn(List.of(
                new Object[]{"terraform","1.7.3"}, new Object[]{"terraform","1.7.3"},
                new Object[]{"tofu",">=1.0.0"}));
        when(task.cache.validateAndNormalizeCoordinates(any(),any(),any(),any())).thenAnswer(i ->
                BinaryCacheService.validateAndNormalize(i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3)));
        var got = new java.util.ArrayList<BinaryCacheService.Coordinates>();
        doAnswer(call -> {
            java.util.Iterator<BinaryCacheService.Coordinates> iterator = call.getArgument(0);
            iterator.forEachRemaining(got::add);
            return null;
        }).when(task.cache).warm(any());
        task.execute(context);
        task.execute(context);
        verify(task.jobs).recentBinaries(argThat(d -> Math.abs(System.currentTimeMillis() - d.getTime()
                - java.time.Duration.ofDays(30).toMillis()) < 10000),any());
        assertEquals(List.of("amd64","arm64"), got.stream().map(BinaryCacheService.Coordinates::arch).toList());
        when(context.getPreviousFireTime()).thenReturn(new Date());
        task.execute(context);
        verify(task.inventory).scan(task.cache);
    }

    @Test void retryImportWithCappedBackoffAndStopAfterRecovery() throws Exception {
        var task = new BinaryMaintenanceJob();
        task.enabled = true;
        task.inventory = mock(BinaryInventory.class);
        task.scheduler = mock(org.quartz.Scheduler.class);
        var context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(org.quartz.JobBuilder.newJob(BinaryMaintenanceJob.class).build());
        when(context.getFireInstanceId()).thenReturn("fire");
        var data = new org.quartz.JobDataMap();
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(task.inventory.initialize(null)).thenThrow(new IllegalStateException());
        for (int delay : List.of(30, 60, 120, 240, 300, 300)) {
            task.execute(context);
            verify(task.scheduler).scheduleJob(argThat((org.quartz.Trigger t) ->
                    t.getJobDataMap().getInt("retrySeconds") == delay));
            data.put("retrySeconds", delay);
            clearInvocations(task.scheduler);
        }
        verify(task.inventory, times(6)).importFailed(true);
        doReturn(true).when(task.inventory).initialize(null);
        task.execute(context);
        verifyNoInteractions(task.scheduler);
    }
}
