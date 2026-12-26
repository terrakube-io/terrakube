package io.terrakube.api.plugin.execution;

import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ExecutionModeGuard {
    private static final Pageable ONE_JOB = PageRequest.of(0, 1);
    private final OrganizationRepository organizations;
    private final JobRepository jobs;
    private final EntityManager entityManager;

    public void lockOrganization(Organization organization) {
        if (organization == null || organization.getId() == null) {
            throw new IllegalArgumentException("An organization is required");
        }
        organizations.lockForUpdate(organization.getId())
                .orElseThrow(() -> new IllegalArgumentException("The organization does not exist"));
    }

    public void lockOrganizations(Organization first, Organization second) {
        if (first == null || second == null || first.getId() == null || second.getId() == null) {
            throw new IllegalArgumentException("Both organizations are required");
        }

        UUID firstId = first.getId();
        UUID secondId = second.getId();
        if (firstId.compareTo(secondId) <= 0) {
            lockOrganization(first);
            if (!firstId.equals(secondId)) {
                lockOrganization(second);
            }
        } else {
            lockOrganization(second);
            lockOrganization(first);
        }
    }

    public ExecutionMode currentMode(Organization organization) {
        return organizations.lockExecutionMode(organization.getId()).orElse(ExecutionMode.remote);
    }

    public void organizationModeChange(Organization organization) {
        lockOrganization(organization);
        if (!jobs.lockActiveInheritingOrganizationMode(organization.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuse();
        }
    }

    public void projectModeChange(Project project) {
        lockOrganization(project.getOrganization());
        if (!jobs.lockActiveInheritingProjectMode(project.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuse();
        }
    }

    public void organizationAgentChange(Organization organization) {
        lockOrganization(organization);
        if (!jobs.lockActiveInheritingOrganizationAgent(
                organization.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuseAgent();
        }
    }

    public void projectAgentChange(Project project) {
        lockOrganization(project.getOrganization());
        if (!jobs.lockActiveInheritingProjectAgent(
                project.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuseAgent();
        }
    }

    public void workspaceAgentChange(Workspace workspace, RequestScope scope) {
        lockOrganization(workspace.getOrganization());
        ensureNoActiveWorkspaceRuns(workspace, scope, "Agent pool");
    }

    public void workspaceModeChange(Workspace workspace) {
        lockOrganization(workspace.getOrganization());
        ensureNoActiveWorkspaceRuns(workspace);
    }

    public void ensureNoActiveWorkspaceRuns(Workspace workspace) {
        ensureNoActiveWorkspaceRuns(workspace, null);
    }

    public void ensureNoActiveWorkspaceRuns(Workspace workspace, RequestScope scope) {
        ensureNoActiveWorkspaceRuns(workspace, scope, "Execution mode");
    }

    private void ensureNoActiveWorkspaceRuns(Workspace workspace, RequestScope scope, String setting) {
        // The locking query does not flush, so include jobs still pending in this transaction.
        if (scope instanceof com.yahoo.elide.core.RequestScope request
                && request.getNewResources().stream()
                .anyMatch(resource -> resource.getObject() instanceof Job job && isActiveFor(job, workspace))) {
            refuse(setting);
        }
        for (var entry : entityManager.unwrap(SessionImplementor.class)
                .getPersistenceContextInternal().reentrantSafeEntityEntries()) {
            if (entry.getKey() instanceof Job job && entry.getValue().getStatus() != Status.DELETED
                    && entry.getValue().getStatus() != Status.GONE
                    && (!entry.getValue().isExistsInDatabase()
                        || (entry.getValue().getLoadedState() != null
                        && !Objects.equals(job.getStatus(), entry.getValue().getLoadedValue("status"))))
                    && isActiveFor(job, workspace)) {
                refuse(setting);
            }
        }
        if (!jobs.lockActiveForWorkspace(workspace.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuse(setting);
        }
    }

    private boolean isActiveFor(Job job, Workspace workspace) {
        Workspace jobWorkspace = job.getWorkspace();
        return jobWorkspace != null && (jobWorkspace == workspace
                || workspace.getId() != null && workspace.getId().equals(jobWorkspace.getId()))
                && (job.getStatus() == null || JobStatus.holdingTheQueue().contains(job.getStatus()));
    }

    private void refuse() {
        refuse("Execution mode");
    }

    private void refuseAgent() {
        refuse("Agent pool");
    }

    private void refuse(String setting) {
        throw new WorkspaceManagementException(HttpStatus.CONFLICT.value(),
                setting + " cannot be changed while an affected workspace has active runs");
    }
}
