package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.project.Project;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Component
@DisallowConcurrentExecution
public class MigrateWorkspaceProjectJob implements Job {

    public static final String ORGANIZATION_ID = "organizationId";
    public static final String PROJECT_ID = "projectId";
    static final String RETRY_DELAY_SECONDS = "retryDelaySeconds";
    static final String DEFERRED_WORKSPACES = "deferredWorkspaces";
    private static final long INITIAL_RETRY_SECONDS = 30;
    private static final long MAX_RETRY_SECONDS = 900;

    @Autowired
    private WorkspaceMigrationPending pending;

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
                pending.clearMigration(orgId, projId);
                return;
            }

            Organization organization = orgOpt.get();
            Project project = projOpt.get();

            String deferredData = context.getMergedJobDataMap().getString(DEFERRED_WORKSPACES);
            Map<UUID, UUID> candidates = new LinkedHashMap<>();
            if (deferredData == null) {
                if (context.getMergedJobDataMap().containsKey(RETRY_DELAY_SECONDS)) {
                    throw new IllegalStateException("Workspace migration retry has no deferred workspace list");
                }
                for (UUID workspaceId : pending.workspaces(orgId, projId)) {
                    candidates.put(workspaceId, null);
                }
            } else {
                Set<UUID> stillPending = new HashSet<>(pending.workspaces(orgId, projId));
                for (String entry : deferredData.split(",")) {
                    String[] ids = entry.split(":", -1);
                    if (ids.length != 2) {
                        throw new IllegalStateException("Invalid deferred workspace entry");
                    }
                    UUID workspaceId = UUID.fromString(ids[0]);
                    if (stillPending.contains(workspaceId)) {
                        candidates.put(workspaceId, ids[1].isEmpty() ? null : UUID.fromString(ids[1]));
                    }
                }
                // A default can change away and back while this project's retry is waiting.
                for (UUID workspaceId : stillPending) {
                    candidates.putIfAbsent(workspaceId, null);
                }
            }
            int assignedCount = 0;
            List<String> deferred = new ArrayList<>();
            for (Map.Entry<UUID, UUID> candidate : candidates.entrySet()) {
                try {
                    if (workspaceProjectAssignmentWriter.assignPendingIfUnchanged(
                            candidate.getKey(), organization, project, candidate.getValue())) {
                        assignedCount++;
                        log.info("Workspace {} updated to project {}", candidate.getKey(), project.getId());
                    } else {
                        log.info("Skipping workspace {}: its organization or project, or the default project, changed",
                                candidate.getKey());
                    }
                } catch (WorkspaceManagementException e) {
                    if (e.getStatus() != HttpStatus.SC_CONFLICT) {
                        throw e;
                    }
                    deferred.add(candidate.getKey() + ":"
                            + (candidate.getValue() == null ? "" : candidate.getValue()));
                    log.warn("Deferring workspace {} project assignment to {} until its active runs finish",
                            candidate.getKey(), project.getId());
                }
            }
            if (!deferred.isEmpty()) {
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
                        .usingJobData(PROJECT_ID, projectIdStr)
                        .usingJobData(RETRY_DELAY_SECONDS, Long.toString(delay))
                        .usingJobData(DEFERRED_WORKSPACES, String.join(",", deferred))
                        .startAt(Date.from(Instant.now().plus(delay, ChronoUnit.SECONDS)))
                        .build();
                context.getScheduler().scheduleJob(retry);
                log.info("Assigned {} workspaces and deferred {} for organization {}; retry scheduled in {} seconds",
                        assignedCount, deferred.size(), organizationIdStr, delay);
            } else {
                log.info("Successfully migrated {} workspaces for organization {}", assignedCount, organizationIdStr);
            }
        } catch (Exception e) {
            log.error("Failed to migrate workspaces for organization {}: {}", organizationIdStr, e.getMessage(), e);
            throw new JobExecutionException(e);
        }
    }
}