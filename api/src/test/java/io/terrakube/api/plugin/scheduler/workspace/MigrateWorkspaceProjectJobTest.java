package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MigrateWorkspaceProjectJobTest {

    private WorkspaceMigrationPending pending;
    private ProjectRepository projectRepository;
    private OrganizationRepository organizationRepository;
    private WorkspaceProjectAssignmentWriter assignmentWriter;
    private MigrateWorkspaceProjectJob job;

    @BeforeEach
    void setUp() {
        pending = Mockito.mock(WorkspaceMigrationPending.class);
        projectRepository = Mockito.mock(ProjectRepository.class);
        organizationRepository = Mockito.mock(OrganizationRepository.class);
        assignmentWriter = Mockito.mock(WorkspaceProjectAssignmentWriter.class);
        job = new MigrateWorkspaceProjectJob();
        ReflectionTestUtils.setField(job, "pending", pending);
        ReflectionTestUtils.setField(job, "projectRepository", projectRepository);
        ReflectionTestUtils.setField(job, "organizationRepository", organizationRepository);
        ReflectionTestUtils.setField(job, "workspaceProjectAssignmentWriter", assignmentWriter);
    }

    @ParameterizedTest
    @CsvSource({ "0, 30", "30, 60", "60, 120", "480, 900", "900, 900" })
    void continuesAssignmentsAndSchedulesRetryWithCappedBackoff(long previousDelay, long expectedDelay) throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project project = new Project();
        project.setId(projectId);
        Workspace blockedWorkspace = workspace();
        Workspace laterWorkspace = workspace();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        if (previousDelay > 0) {
            data.put(MigrateWorkspaceProjectJob.RETRY_DELAY_SECONDS, Long.toString(previousDelay));
            data.put(MigrateWorkspaceProjectJob.DEFERRED_WORKSPACES,
                    blockedWorkspace.getId() + ":," + laterWorkspace.getId() + ":");
        }
        JobDetail detail = JobBuilder.newJob(MigrateWorkspaceProjectJob.class)
                .withIdentity("workspace-migration-test", "test")
                .usingJobData(data)
                .build();
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getJobDetail()).thenReturn(detail);
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(project));
        when(pending.workspaces(organizationId, projectId))
                .thenReturn(List.of(blockedWorkspace.getId(), laterWorkspace.getId()));
        Mockito.doThrow(new WorkspaceManagementException(409, "Workspace has active runs"))
                .when(assignmentWriter).assignPendingIfUnchanged(blockedWorkspace.getId(), organization, project, null);
        when(assignmentWriter.assignPendingIfUnchanged(laterWorkspace.getId(), organization, project, null)).thenReturn(true);

        Instant before = Instant.ofEpochMilli(System.currentTimeMillis());
        job.execute(context);
        Instant after = Instant.now();

        verify(assignmentWriter).assignPendingIfUnchanged(blockedWorkspace.getId(), organization, project, null);
        verify(assignmentWriter).assignPendingIfUnchanged(laterWorkspace.getId(), organization, project, null);
        ArgumentCaptor<Trigger> retryCaptor = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(retryCaptor.capture());
        assertThat(retryCaptor.getValue().getJobKey()).isEqualTo(detail.getKey());
        assertThat(retryCaptor.getValue().getJobDataMap().getString(MigrateWorkspaceProjectJob.RETRY_DELAY_SECONDS))
                .isEqualTo(Long.toString(expectedDelay));
        assertThat(retryCaptor.getValue().getJobDataMap().getString(MigrateWorkspaceProjectJob.DEFERRED_WORKSPACES))
                .isEqualTo(blockedWorkspace.getId() + ":");
        assertThat(retryCaptor.getValue().getStartTime().toInstant())
                .isBetween(before.plusSeconds(expectedDelay), after.plusSeconds(expectedDelay));
    }

    @Test
    void doesNotRetryOtherWorkspaceManagementErrors() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project project = new Project();
        project.setId(projectId);
        Workspace workspace = workspace();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(project));
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(workspace.getId()));
        Mockito.doThrow(new WorkspaceManagementException(403, "Assignment forbidden"))
                .when(assignmentWriter).assignPendingIfUnchanged(workspace.getId(), organization, project, null);

        assertThatThrownBy(() -> job.execute(context)).isInstanceOf(org.quartz.JobExecutionException.class)
                .hasCauseInstanceOf(WorkspaceManagementException.class);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void doesNotScheduleRetryWhenAllAssignmentsSucceed() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project project = new Project();
        project.setId(projectId);
        Workspace workspace = workspace();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(MigrateWorkspaceProjectJob.class)
                .withIdentity("workspace-migration-test", "test").usingJobData(data).build());
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(project));
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(workspace.getId()));

        job.execute(context);

        verify(assignmentWriter).assignPendingIfUnchanged(workspace.getId(), organization, project, null);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void migratesOnlyUnassignedWorkspaces() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project target = new Project();
        target.setId(projectId);
        Project otherProject = new Project();
        otherProject.setId(UUID.randomUUID());
        Workspace unassigned = workspace();
        Workspace alreadyAssigned = workspace();
        alreadyAssigned.setProject(otherProject);
        Workspace targetAssigned = workspace();
        targetAssigned.setProject(target);
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(target));
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(unassigned.getId()));
        when(assignmentWriter.assignPendingIfUnchanged(unassigned.getId(), organization, target, null)).thenReturn(true);

        job.execute(context);

        verify(assignmentWriter).assignPendingIfUnchanged(unassigned.getId(), organization, target, null);
        verify(assignmentWriter, never()).assignPendingIfUnchanged(alreadyAssigned.getId(), organization, target, null);
        verify(assignmentWriter, never()).assignPendingIfUnchanged(targetAssigned.getId(), organization, target, null);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void skipsWorkspaceReassignedConcurrently() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project target = new Project();
        target.setId(projectId);
        Workspace concurrentlyReassigned = workspace();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(target));
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(concurrentlyReassigned.getId()));
        when(assignmentWriter.assignPendingIfUnchanged(concurrentlyReassigned.getId(), organization, target, null))
                .thenReturn(false);

        job.execute(context);

        verify(assignmentWriter).assignPendingIfUnchanged(concurrentlyReassigned.getId(), organization, target, null);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void retryVisitsCurrentPendingWorkspacesWhenDefaultChangesBack() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project target = new Project();
        target.setId(projectId);
        Project original = new Project();
        original.setId(UUID.randomUUID());
        Workspace blocked = workspace();
        Workspace newlyPending = workspace();
        Workspace alreadyAssigned = workspace();
        alreadyAssigned.setProject(original);
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobDetail detail = JobBuilder.newJob(MigrateWorkspaceProjectJob.class)
                .withIdentity("workspace-migration-test", "test").usingJobData(data).build();
        Scheduler scheduler = Mockito.mock(Scheduler.class);
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(context.getJobDetail()).thenReturn(detail);
        when(context.getScheduler()).thenReturn(scheduler);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(target));
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(blocked.getId()));
        Mockito.doThrow(new WorkspaceManagementException(409, "Workspace has active runs"))
                .when(assignmentWriter).assignPendingIfUnchanged(blocked.getId(), organization, target, null);

        job.execute(context);

        ArgumentCaptor<Trigger> retryCaptor = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(retryCaptor.capture());
        JobDataMap retryData = new JobDataMap(data);
        retryData.putAll(retryCaptor.getValue().getJobDataMap());
        assertThat(retryData.getString(MigrateWorkspaceProjectJob.DEFERRED_WORKSPACES))
                .isEqualTo(blocked.getId() + ":");
        Mockito.reset(assignmentWriter, pending, scheduler);
        when(context.getMergedJobDataMap()).thenReturn(retryData);
        when(pending.workspaces(organizationId, projectId)).thenReturn(List.of(blocked.getId(), newlyPending.getId()));
        when(assignmentWriter.assignPendingIfUnchanged(blocked.getId(), organization, target, null))
                .thenReturn(false);

        job.execute(context);

        verify(pending).workspaces(organizationId, projectId);
        verify(assignmentWriter).assignPendingIfUnchanged(blocked.getId(), organization, target, null);
        verify(assignmentWriter).assignPendingIfUnchanged(newlyPending.getId(), organization, target, null);
        verify(assignmentWriter, never()).assignPendingIfUnchanged(
                org.mockito.ArgumentMatchers.eq(alreadyAssigned.getId()), any(), any(), isNull());
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    @Test
    void legacyRetryWithoutDeferredWorkspaceListDoesNotRescan() {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Organization organization = new Organization();
        Project project = new Project();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        data.put(MigrateWorkspaceProjectJob.RETRY_DELAY_SECONDS, "30");
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(organization));
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(project));

        assertThatThrownBy(() -> job.execute(context)).isInstanceOf(org.quartz.JobExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        verify(pending, never()).workspaces(any(), any());
    }

    @Test
    void clearsPendingCandidatesWhenOrganizationIsMissing() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.empty());
        when(projectRepository.findById(projectId)).thenReturn(Optional.of(new Project()));

        job.execute(context);

        verify(pending).clearMigration(organizationId, projectId);
        verify(pending, never()).workspaces(any(), any());
    }

    @Test
    void clearsPendingCandidatesWhenProjectIsMissing() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        JobDataMap data = new JobDataMap();
        data.put(MigrateWorkspaceProjectJob.ORGANIZATION_ID, organizationId.toString());
        data.put(MigrateWorkspaceProjectJob.PROJECT_ID, projectId.toString());
        JobExecutionContext context = Mockito.mock(JobExecutionContext.class);
        when(context.getMergedJobDataMap()).thenReturn(data);
        when(organizationRepository.findById(organizationId)).thenReturn(Optional.of(new Organization()));
        when(projectRepository.findById(projectId)).thenReturn(Optional.empty());

        job.execute(context);

        verify(pending).clearMigration(organizationId, projectId);
        verify(pending, never()).workspaces(any(), any());
    }

    private Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        return workspace;
    }
}
