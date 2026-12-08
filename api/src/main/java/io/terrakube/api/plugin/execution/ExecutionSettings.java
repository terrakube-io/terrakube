package io.terrakube.api.plugin.execution;

import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;

public final class ExecutionSettings {
    private ExecutionSettings() {
    }

    public static ExecutionMode mode(Workspace workspace) {
        if (!workspace.isInheritExecutionMode()) {
            return workspace.getExecutionMode() == null ? ExecutionMode.remote : workspace.getExecutionMode();
        }
        Project project = workspace.getProject();
        if (project != null && project.getDefaultExecutionMode() != null) {
            return ExecutionMode.valueOf(project.getDefaultExecutionMode());
        }
        Organization organization = workspace.getOrganization();
        return organization == null || organization.getExecutionMode() == null
                ? ExecutionMode.remote : organization.getExecutionMode();
    }

    public static Agent agent(Workspace workspace) {
        if (!workspace.isInheritAgent()) {
            return workspace.getAgent();
        }
        Project project = workspace.getProject();
        if (project != null && !project.isInheritAgent()) {
            return project.getDefaultAgent();
        }
        Organization organization = workspace.getOrganization();
        return organization == null ? null : organization.getDefaultAgent();
    }
}
