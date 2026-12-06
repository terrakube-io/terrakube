package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Component
@DisallowConcurrentExecution
public class MigrateWorkspaceProjectJob implements Job {

    public static final String ORGANIZATION_ID = "organizationId";
    public static final String PROJECT_ID = "projectId";
    private static final long RETRY_DELAY_SECONDS = 30;

    @Autowired
    private WorkspaceRepository workspaceRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private OrganizationRepository organizationRepository;

    @Autowired
    private WorkspaceProjectAssignmentWriter workspaceProjectAssignmentWriter;

    @Override
    @Transactional
    public void execute(JobExecutionContext context) throws JobExecutionException {
        String organizationIdStr = context.getMergedJobDataMap().getString(ORGANIZATION_ID);
        String projectIdStr = context.getMergedJobDataMap().getString(PROJECT_ID);

        log.info("Starting workspace migration to default project {} for organization {}", projectIdStr, organizationIdStr);

        try {
            UUID orgId = UUID.fromString(organizationIdStr);
            UUID projId = UUID.fromString(projectIdStr);

            Optional<Organization> orgOpt = organizationRepository.findById(orgId);
            Optional<Project> projOpt = projectRepository.findById(projId);

            if (orgOpt.isEmpty() || projOpt.isEmpty()) {
                log.warn("Organization {} or Project {} not found. Aborting workspace migration.", organizationIdStr, projectIdStr);
                return;
            }

            Organization organization = orgOpt.get();
            Project project = projOpt.get();

            List<Workspace> workspaces = workspaceRepository.findAllByOrganization(organization);
            int assignedCount = 0;
            int deferredCount = 0;
            for (Workspace workspace : workspaces) {
                // If the workspace does not already have this project assigned
                if (workspace.getProject() == null || !workspace.getProject().getId().equals(projId)) {
                    try {
                        workspaceProjectAssignmentWriter.assign(workspace.getId(), project);
                        assignedCount++;
                        log.info("Workspace {} updated to project {}", workspace.getId(), project.getId());
                    } catch (WorkspaceManagementException e) {
                        deferredCount++;
                        log.warn("Deferring workspace {} project assignment to {} until its active runs finish",
                                workspace.getId(), project.getId());
                    }
                }
            }
            if (deferredCount > 0) {
                Trigger retry = TriggerBuilder.newTrigger()
                        .forJob(context.getJobDetail())
                        .withIdentity("WorkspaceMigrationRetry_" + UUID.randomUUID(),
                                context.getJobDetail().getKey().getGroup())
                        .startAt(Date.from(Instant.now().plus(RETRY_DELAY_SECONDS, ChronoUnit.SECONDS)))
                        .build();
                context.getScheduler().scheduleJob(retry);
                log.info("Assigned {} workspaces and deferred {} for organization {}; retry scheduled in {} seconds",
                        assignedCount, deferredCount, organizationIdStr, RETRY_DELAY_SECONDS);
            } else {
                log.info("Successfully migrated {} workspaces for organization {}", assignedCount, organizationIdStr);
            }
        } catch (Exception e) {
            log.error("Failed to migrate workspaces for organization {}: {}", organizationIdStr, e.getMessage(), e);
            throw new JobExecutionException(e);
        }
    }
}