package io.terrakube.api.plugin.scheduler.drift;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Quartz job fired by a per-workspace custom cron trigger for workspaces configured with
 * {@link DriftScheduleMode#CUSTOM}.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
@AllArgsConstructor
public class WorkspaceDriftCustomTriggerJob implements org.quartz.Job {

    public static final String WORKSPACE_ID = "workspaceId";

    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final WorkspaceDriftDispatchService workspaceDriftDispatchService;

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        JobDataMap dataMap = context.getJobDetail().getJobDataMap();
        String workspaceIdRaw = dataMap.getString(WORKSPACE_ID);
        if (workspaceIdRaw == null || workspaceIdRaw.isBlank()) {
            return;
        }

        UUID workspaceId;
        try {
            workspaceId = UUID.fromString(workspaceIdRaw);
        } catch (IllegalArgumentException e) {
            log.warn("Invalid workspaceId {} in custom drift trigger", workspaceIdRaw);
            return;
        }

        Workspace workspace = workspaceRepository.findById(workspaceId).orElse(null);
        if (workspace == null || workspace.isDeleted() || workspace.isLocked()
                || !workspace.isDriftDetectionEnabled()
                || workspace.getDriftScheduleMode() != DriftScheduleMode.CUSTOM
                || Boolean.TRUE.equals(workspace.getDriftAutoPaused())
                || workspace.getExecutionMode() == ExecutionMode.local
                || JobStatus.NeverExecuted.equals(workspace.getLastJobStatus())) {
            log.debug("Skipping custom drift check for workspace {}: ineligible or disabled", workspaceIdRaw);
            return;
        }

        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            log.debug("Skipping custom drift check for workspace {} because active jobs exist: {}",
                    workspace.getName(), activeJobs);
            return;
        }

        workspaceDriftDispatchService.dispatchDriftCheck(workspace, "serviceAccount");
    }
}
