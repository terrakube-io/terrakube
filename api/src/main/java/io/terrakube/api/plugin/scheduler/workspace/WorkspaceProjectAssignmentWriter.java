package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WorkspaceProjectAssignmentWriter {
    private final WorkspaceRepository workspaces;
    private final ProjectRepository projects;
    private final ExecutionModeGuard guard;
    private final EntityManager entityManager;

    @Transactional
    public Workspace create(Workspace workspace) {
        guard.lockOrganization(workspace.getOrganization());
        Project project = workspace.getProject();
        if (project != null) {
            UUID organizationId = projects.findOrganizationId(project.getId()).orElseThrow();
            if (!workspace.getOrganization().getId().equals(organizationId)) {
                throw new IllegalArgumentException("The project does not belong to the workspace organization");
            }
        }
        return workspaces.save(workspace);
    }

    @Transactional
    public void assign(UUID workspaceId, Project project) {
        Workspace workspace = workspaces.findById(workspaceId).orElseThrow();
        guard.lockOrganization(workspace.getOrganization());
        entityManager.refresh(workspace);
        entityManager.refresh(workspace.getOrganization());
        project = projects.findById(project.getId()).orElseThrow();
        entityManager.refresh(project);
        if (project.getOrganization() == null
                || !workspace.getOrganization().getId().equals(project.getOrganization().getId())) {
            throw new IllegalArgumentException("The project does not belong to the workspace organization");
        }
        if (workspace.isInheritExecutionMode()) {
            ExecutionMode before = ExecutionSettings.mode(workspace);
            ExecutionMode after = project.getDefaultExecutionMode() == null
                    ? workspace.getOrganization().getExecutionMode()
                    : ExecutionMode.valueOf(project.getDefaultExecutionMode());
            if (after == null) {
                after = ExecutionMode.remote;
            }
            if (before != after) {
                guard.workspaceModeChange(workspace);
            }
        }
        workspace.setProject(project);
        workspaces.save(workspace);
    }
}
