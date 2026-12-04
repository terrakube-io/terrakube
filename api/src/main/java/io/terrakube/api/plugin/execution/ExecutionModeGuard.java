package io.terrakube.api.plugin.execution;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import org.apache.hc.core5.http.HttpStatus;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ExecutionModeGuard {
    private static final Pageable ONE_JOB = PageRequest.of(0, 1);
    private final OrganizationRepository organizations;
    private final JobRepository jobs;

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

    public void workspaceModeChange(Workspace workspace) {
        lockOrganization(workspace.getOrganization());
        ensureNoActiveWorkspaceRuns(workspace);
    }

    public void ensureNoActiveWorkspaceRuns(Workspace workspace) {
        if (!jobs.lockActiveForWorkspace(workspace.getId(), JobStatus.holdingTheQueue(), ONE_JOB).isEmpty()) {
            refuse();
        }
    }

    private void refuse() {
        throw new WorkspaceManagementException(HttpStatus.SC_CONFLICT,
                "Execution mode cannot be changed while an affected workspace has active runs");
    }
}
