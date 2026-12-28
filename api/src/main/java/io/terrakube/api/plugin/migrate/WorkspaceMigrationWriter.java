package io.terrakube.api.plugin.migrate;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceMigrationPending;
import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.ExecutionAgentValidation;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WorkspaceMigrationWriter {
    private final WorkspaceRepository workspaces;
    private final OrganizationRepository organizations;
    private final JobRepository jobs;
    private final HistoryRepository histories;
    private final ExecutionModeGuard guard;
    private final EntityManager entityManager;
    private final WorkspaceMigrationPending pending;

    @Transactional
    public void move(UUID workspaceId, UUID expectedSourceId, UUID targetId) {
        Workspace workspace = workspaces.findById(workspaceId).orElseThrow();
        Organization source = organizations.findById(expectedSourceId).orElseThrow();
        Organization target = organizations.findById(targetId).orElseThrow();
        guard.lockOrganizations(source, target);
        UUID actualSource = workspaces.lockOrganizationId(workspaceId).orElseThrow();
        if (!expectedSourceId.equals(actualSource)) {
            throw new IllegalStateException("The workspace changed organization during migration");
        }
        entityManager.refresh(workspace);
        entityManager.refresh(source);
        entityManager.refresh(target);
        if (workspace.isLocked() || workspace.isDeleted()) {
            throw new IllegalStateException("A locked or deleted workspace cannot be migrated");
        }
        if (!workspace.isInheritAgent()) {
            ExecutionAgentValidation.validate(target, workspace.getAgent());
        }
        Project project = workspace.getProject();
        if (project != null && !targetId.equals(project.getOrganization().getId())) {
            throw new IllegalArgumentException("Move the workspace out of its project before migrating it");
        }
        ExecutionMode before = ExecutionSettings.mode(workspace);
        if (workspace.isInheritExecutionMode()
                && (project == null || project.getDefaultExecutionMode() == null)) {
            ExecutionMode after = target.getExecutionMode() == null ? ExecutionMode.remote : target.getExecutionMode();
            if (before != after) {
                guard.ensureNoActiveWorkspaceRuns(workspace);
            }
        }
        if (workspace.isInheritAgent() && (project == null || project.isInheritAgent())) {
            Agent currentAgent = ExecutionSettings.agent(workspace);
            Agent targetAgent = target.getDefaultAgent();
            UUID currentAgentId = currentAgent == null ? null : currentAgent.getId();
            UUID targetAgentId = targetAgent == null ? null : targetAgent.getId();
            if (!Objects.equals(currentAgentId, targetAgentId)) {
                guard.workspaceAgentChange(workspace, null);
            }
        }
        if (workspace.isInheritAgent() && workspace.getAgent() != null
                && (workspace.getAgent().getOrganization() == null
                    || !targetId.equals(workspace.getAgent().getOrganization().getId()))) {
            workspace.setAgent(null);
        }
        pending.clearWorkspace(workspaceId);
        workspace.setOrganization(target);
        workspaces.save(workspace);
        for (Job job : workspace.getJob()) {
            job.setOrganization(target);
            jobs.save(job);
        }
        for (History history : workspace.getHistory()) {
            history.setOutput(history.getOutput().replace(expectedSourceId.toString(), targetId.toString()));
            histories.save(history);
        }
    }
}
