package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.WorkspaceRepository;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MigrateWorkspaceProjectJobTest {

    private WorkspaceRepository workspaceRepository;
    private ProjectRepository projectRepository;
    private OrganizationRepository organizationRepository;
    private WorkspaceProjectAssignmentWriter assignmentWriter;
    private MigrateWorkspaceProjectJob job;

    @BeforeEach
    void setUp() {
        workspaceRepository = Mockito.mock(WorkspaceRepository.class);
        projectRepository = Mockito.mock(ProjectRepository.class);
        organizationRepository = Mockito.mock(OrganizationRepository.class);
        assignmentWriter = Mockito.mock(WorkspaceProjectAssignmentWriter.class);
        job = new MigrateWorkspaceProjectJob();
        ReflectionTestUtils.setField(job, "workspaceRepository", workspaceRepository);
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
        when(workspaceRepository.findAllByOrganization(organization))
                .thenReturn(List.of(blockedWorkspace, laterWorkspace));
        Mockito.doThrow(new WorkspaceManagementException(409, "Workspace has active runs"))
                .when(assignmentWriter).assign(blockedWorkspace.getId(), project);

        Instant before = Instant.ofEpochMilli(System.currentTimeMillis());
        job.execute(context);
        Instant after = Instant.now();

        verify(assignmentWriter).assign(blockedWorkspace.getId(), project);
        verify(assignmentWriter).assign(laterWorkspace.getId(), project);
        ArgumentCaptor<Trigger> retryCaptor = ArgumentCaptor.forClass(Trigger.class);
        verify(scheduler).scheduleJob(retryCaptor.capture());
        assertThat(retryCaptor.getValue().getJobKey()).isEqualTo(detail.getKey());
        assertThat(retryCaptor.getValue().getJobDataMap().getString(MigrateWorkspaceProjectJob.RETRY_DELAY_SECONDS))
                .isEqualTo(Long.toString(expectedDelay));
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
        when(workspaceRepository.findAllByOrganization(organization)).thenReturn(List.of(workspace));
        Mockito.doThrow(new WorkspaceManagementException(403, "Assignment forbidden"))
                .when(assignmentWriter).assign(workspace.getId(), project);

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
        when(workspaceRepository.findAllByOrganization(organization)).thenReturn(List.of(workspace));

        job.execute(context);

        verify(assignmentWriter).assign(workspace.getId(), project);
        verify(scheduler, never()).scheduleJob(any(Trigger.class));
    }

    private Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        return workspace;
    }
}
