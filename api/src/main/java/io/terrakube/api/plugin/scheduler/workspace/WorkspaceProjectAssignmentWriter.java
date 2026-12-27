package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.execution.ExecutionSettings;
import io.terrakube.api.plugin.project.ProjectDefaultTagService;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WorkspaceProjectAssignmentWriter {
    private final WorkspaceRepository workspaces;
    private final ProjectRepository projects;
    private final ExecutionModeGuard guard;
    private final EntityManager entityManager;
    private final WorkspaceMigrationPending pending;
    private final ProjectDefaultTagService projectDefaultTags;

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
    public void applyOrganizationDefaultProject(Workspace workspace) {
        if (workspace.getProject() != null) {
            return;
        }
        Organization requestedOrganization = workspace.getOrganization();
        guard.lockOrganization(requestedOrganization);
        Organization organization = entityManager.find(Organization.class, requestedOrganization.getId());
        if (!hasUnflushedChanges(organization)) {
            entityManager.refresh(organization);
        }
        workspace.setOrganization(organization);

        String defaultProjectId = organization.getDefault_project_id();
        if (defaultProjectId == null || defaultProjectId.isBlank()) {
            return;
        }

        Project project = projects.findById(UUID.fromString(defaultProjectId)).orElseThrow(
                () -> new IllegalStateException("The organization's default project does not exist"));
        if (project.getOrganization() == null
                || !organization.getId().equals(project.getOrganization().getId())) {
            throw new IllegalStateException("The organization's default project belongs to another organization");
        }
        workspace.setProject(project);
    }

    private boolean hasUnflushedChanges(Organization organization) {
        SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
        EntityEntry entry = session.getPersistenceContextInternal().getEntry(organization);
        if (entry == null || !entry.isExistsInDatabase() || entry.getLoadedState() == null) {
            return true;
        }
        return entry.getPersister().findDirty(entry.getPersister().getPropertyValues(organization),
                entry.getLoadedState(), organization, session) != null;
    }

    @Transactional
    public void assign(UUID workspaceId, Project project) {
        Workspace workspace = workspaces.findById(workspaceId).orElseThrow();
        guard.lockOrganization(workspace.getOrganization());
        entityManager.refresh(workspace);
        entityManager.refresh(workspace.getOrganization());
        assignLocked(workspace, project);
    }

    @Transactional
    public boolean assignIfUnchanged(UUID workspaceId, Organization organization, Project project,
            UUID expectedProjectId) {
        guard.lockOrganization(organization);
        return assignIfUnchangedLocked(workspaceId, organization, project, expectedProjectId);
    }

    @Transactional
    public boolean assignPendingIfUnchanged(UUID workspaceId, Organization organization, Project project,
            UUID expectedProjectId) {
        guard.lockOrganization(organization);
        if (!pending.contains(workspaceId, organization.getId(), project.getId())) {
            return false;
        }
        boolean assigned = assignIfUnchangedLocked(workspaceId, organization, project, expectedProjectId);
        if (assigned) {
            projectDefaultTags.copyDefaults(workspaces.findById(workspaceId).orElseThrow());
        }
        pending.complete(workspaceId, organization.getId(), project.getId());
        return assigned;
    }

    private boolean assignIfUnchangedLocked(UUID workspaceId, Organization organization, Project project,
            UUID expectedProjectId) {
        if (!workspaces.lockOrganizationId(workspaceId).filter(organization.getId()::equals).isPresent()) {
            return false;
        }
        Workspace workspace = workspaces.findById(workspaceId).orElseThrow();
        entityManager.refresh(workspace);
        Organization currentOrganization = entityManager.find(Organization.class, organization.getId());
        entityManager.refresh(currentOrganization);
        UUID currentProjectId = workspace.getProject() == null ? null : workspace.getProject().getId();
        if (!Objects.equals(currentProjectId, expectedProjectId)
                || !project.getId().toString().equalsIgnoreCase(currentOrganization.getDefault_project_id())) {
            return false;
        }
        assignLocked(workspace, project);
        return true;
    }

    private void assignLocked(Workspace workspace, Project project) {
        if (workspace.getProject() != null) {
            entityManager.refresh(workspace.getProject());
        }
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
        if (workspace.isInheritAgent()) {
            Agent before = ExecutionSettings.agent(workspace);
            Agent after = project.isInheritAgent() ? workspace.getOrganization().getDefaultAgent()
                    : project.getDefaultAgent();
            if (!Objects.equals(before == null ? null : before.getId(), after == null ? null : after.getId())) {
                guard.workspaceAgentChange(workspace, null);
            }
        }
        workspace.setProject(project);
        workspaces.save(workspace);
    }
}
