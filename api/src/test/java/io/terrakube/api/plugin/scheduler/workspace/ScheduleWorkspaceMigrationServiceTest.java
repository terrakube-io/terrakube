package io.terrakube.api.plugin.scheduler.workspace;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quartz.JobDetail;
import org.quartz.JobPersistenceException;
import org.quartz.JobKey;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;

class ScheduleWorkspaceMigrationServiceTest {

    private Scheduler scheduler;
    private WorkspaceMigrationPending pending;
    private ScheduleWorkspaceMigrationService service;

    @BeforeEach
    void setUp() {
        scheduler = mock(Scheduler.class);
        pending = mock(WorkspaceMigrationPending.class);
        service = new ScheduleWorkspaceMigrationService();
        ReflectionTestUtils.setField(service, "scheduler", scheduler);
        ReflectionTestUtils.setField(service, "pending", pending);
    }

    @Test
    void recoversMigrationAfterInitialSchedulingFailure() throws Exception {
        UUID organizationId = UUID.randomUUID();
        String projectId = UUID.randomUUID().toString();
        JobKey jobKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + projectId, "WorkspaceMigrationGroup");
        when(pending.migrations()).thenReturn(List.of(
                new WorkspaceMigrationPending.Migration(organizationId, UUID.fromString(projectId))));
        when(scheduler.checkExists(jobKey)).thenReturn(false, false, true);
        doThrow(new SchedulerException("Temporary Quartz failure"))
                .doReturn(new Date())
                .when(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));

        service.triggerWorkspaceMigration(organizationId.toString(), projectId);
        service.recoverPendingMigrations();
        service.recoverPendingMigrations();

        verify(scheduler, times(2)).scheduleJob(any(JobDetail.class), any(Trigger.class));
        verify(scheduler, never()).deleteJob(jobKey);
    }

    @Test
    void recoverySchedulesCurrentProjectWhenAnOlderProjectJobStillExists() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID oldProject = UUID.randomUUID();
        UUID currentProject = UUID.randomUUID();
        JobKey oldKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + oldProject,
                "WorkspaceMigrationGroup");
        JobKey currentKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + currentProject,
                "WorkspaceMigrationGroup");
        when(pending.migrations()).thenReturn(List.of(
                new WorkspaceMigrationPending.Migration(organizationId, currentProject)));
        when(scheduler.checkExists(oldKey)).thenReturn(true);
        when(scheduler.checkExists(currentKey)).thenReturn(false, false, true);
        doThrow(new SchedulerException("Temporary Quartz failure")).doReturn(new Date())
                .when(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));

        service.triggerWorkspaceMigration(organizationId.toString(), currentProject.toString());
        service.recoverPendingMigrations();
        service.recoverPendingMigrations();

        ArgumentCaptor<JobDetail> jobCaptor = ArgumentCaptor.forClass(JobDetail.class);
        verify(scheduler, times(2)).scheduleJob(jobCaptor.capture(), any(Trigger.class));
        assertThat(jobCaptor.getAllValues()).allSatisfy(job -> {
            assertThat(job.getKey()).isEqualTo(currentKey);
            assertThat(job.getJobDataMap().getString(MigrateWorkspaceProjectJob.PROJECT_ID))
                    .isEqualTo(currentProject.toString());
        });
        verify(scheduler, never()).deleteJob(any(JobKey.class));
    }

    @Test
    void doesNotScheduleWithoutPendingMigration() throws Exception {
        when(pending.migrations()).thenReturn(List.of());
        service.recoverPendingMigrations();
        verify(scheduler, never()).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void coalescesWhenAnotherReplicaSchedulesTheSameJobFirst() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        JobKey jobKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + projectId,
                "WorkspaceMigrationGroup");
        when(scheduler.checkExists(jobKey)).thenReturn(false);
        doThrow(new ObjectAlreadyExistsException("already scheduled")).when(scheduler)
                .scheduleJob(any(JobDetail.class), any(Trigger.class));

        service.triggerWorkspaceMigration(organizationId.toString(), projectId.toString());

        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
    }

    @Test
    void coalescesAJobStoreDuplicateWhenTheConcurrentJobIsNowVisible() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        JobKey jobKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + projectId,
                "WorkspaceMigrationGroup");
        when(scheduler.checkExists(jobKey)).thenReturn(false, true);
        doThrow(new JobPersistenceException("duplicate job key")).when(scheduler)
                .scheduleJob(any(JobDetail.class), any(Trigger.class));

        service.triggerWorkspaceMigration(organizationId.toString(), projectId.toString());

        verify(scheduler).scheduleJob(any(JobDetail.class), any(Trigger.class));
        verify(scheduler, times(2)).checkExists(jobKey);
    }

    @Test
    void canonicalizesUuidCaseBeforeCreatingTheQuartzJobKey() throws Exception {
        UUID organizationId = UUID.fromString("abcdefab-cdef-abcd-efab-cdefabcdefab");
        UUID projectId = UUID.fromString("fedcba98-7654-3210-fedc-ba9876543210");
        JobKey canonicalKey = new JobKey("WorkspaceMigration_" + organizationId + "_" + projectId,
                "WorkspaceMigrationGroup");
        when(scheduler.checkExists(canonicalKey)).thenReturn(false);

        service.triggerWorkspaceMigration(organizationId.toString().toUpperCase(Locale.ROOT),
                projectId.toString().toUpperCase(Locale.ROOT));

        ArgumentCaptor<JobDetail> jobCaptor = ArgumentCaptor.forClass(JobDetail.class);
        verify(scheduler).scheduleJob(jobCaptor.capture(), any(Trigger.class));
        assertThat(jobCaptor.getValue().getKey()).isEqualTo(canonicalKey);
        assertThat(jobCaptor.getValue().getJobDataMap().getString(MigrateWorkspaceProjectJob.ORGANIZATION_ID))
                .isEqualTo(organizationId.toString());
        assertThat(jobCaptor.getValue().getJobDataMap().getString(MigrateWorkspaceProjectJob.PROJECT_ID))
                .isEqualTo(projectId.toString());
    }
}
