package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.core5.http.HttpStatus;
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
    static final String RETRY_DELAY_SECONDS = "retryDelaySeconds";
    private static final long INITIAL_RETRY_SECONDS = 30;
    private static final long MAX_RETRY_SECONDS = 900;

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
                        if (e.getStatus() != HttpStatus.SC_CONFLICT) {
                            throw e;
                        }
                        deferredCount++;
                        log.warn("Deferring workspace {} project assignment to {} until its active runs finish",
                                workspace.getId(), project.getId());
                    }
                }
            }
            if (deferredCount > 0) {
                String previousDelay = context.getMergedJobDataMap().getString(RETRY_DELAY_SECONDS);
                long delay = previousDelay == null ? INITIAL_RETRY_SECONDS
                        : Math.min(Math.min(Long.parseLong(previousDelay), MAX_RETRY_SECONDS) * 2, MAX_RETRY_SECONDS);
                if (delay <= 0) {
                    throw new IllegalStateException("Workspace migration retry delay must be positive");
                }
                Trigger retry = TriggerBuilder.newTrigger()
                        .forJob(context.getJobDetail())
                        .withIdentity("WorkspaceMigrationRetry_" + UUID.randomUUID(),
                                context.getJobDetail().getKey().getGroup())
                        .usingJobData(RETRY_DELAY_SECONDS, Long.toString(delay))
                        .startAt(Date.from(Instant.now().plus(delay, ChronoUnit.SECONDS)))
                        .build();
                context.getScheduler().scheduleJob(retry);
                log.info("Assigned {} workspaces and deferred {} for organization {}; retry scheduled in {} seconds",
                        assignedCount, deferredCount, organizationIdStr, delay);
            } else {
                log.info("Successfully migrated {} workspaces for organization {}", assignedCount, organizationIdStr);
            }
        } catch (Exception e) {
            log.error("Failed to migrate workspaces for organization {}: {}", organizationIdStr, e.getMessage(), e);
            throw new JobExecutionException(e);
        }
    }
}