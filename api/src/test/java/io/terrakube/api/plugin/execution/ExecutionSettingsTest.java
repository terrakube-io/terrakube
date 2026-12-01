package io.terrakube.api.plugin.execution;

import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionSettingsTest {
    @Test
    void resolvesModeAndAgentIndependentlyAndTracksParentChanges() {
        Organization org = new Organization();
        Agent orgAgent = new Agent();
        Agent projectAgent = new Agent();
        Agent workspaceAgent = new Agent();
        org.setExecutionMode(ExecutionMode.remote);
        org.setDefaultAgent(orgAgent);

        Project project = new Project();
        project.setOrganization(org);
        project.setDefaultExecutionMode("local");
        project.setInheritAgent(false);
        project.setDefaultAgent(projectAgent);

        Workspace workspace = new Workspace();
        workspace.setOrganization(org);
        workspace.setProject(project);
        workspace.setExecutionMode(ExecutionMode.remote);
        workspace.setAgent(workspaceAgent);
        workspace.setInheritExecutionMode(true);
        workspace.setInheritAgent(true);

        assertThat(ExecutionSettings.mode(workspace)).isEqualTo(ExecutionMode.local);
        assertThat(ExecutionSettings.agent(workspace)).isSameAs(projectAgent);

        project.setDefaultExecutionMode(null);
        project.setInheritAgent(true);
        assertThat(ExecutionSettings.mode(workspace)).isEqualTo(ExecutionMode.remote);
        assertThat(ExecutionSettings.agent(workspace)).isSameAs(orgAgent);

        org.setExecutionMode(ExecutionMode.local);
        org.setDefaultAgent(null);
        assertThat(ExecutionSettings.mode(workspace)).isEqualTo(ExecutionMode.local);
        assertThat(ExecutionSettings.agent(workspace)).isNull();

        workspace.setInheritExecutionMode(false);
        workspace.setInheritAgent(false);
        assertThat(ExecutionSettings.mode(workspace)).isEqualTo(ExecutionMode.remote);
        assertThat(ExecutionSettings.agent(workspace)).isSameAs(workspaceAgent);
    }

    @Test
    void projectCanOverrideAgentWithTheDefaultExecutorWhileInheritingMode() {
        Organization org = new Organization();
        org.setDefaultAgent(new Agent());
        Project project = new Project();
        project.setInheritAgent(false);
        Workspace workspace = new Workspace();
        workspace.setOrganization(org);
        workspace.setProject(project);
        workspace.setInheritExecutionMode(true);
        workspace.setInheritAgent(true);

        assertThat(ExecutionSettings.mode(workspace)).isEqualTo(ExecutionMode.remote);
        assertThat(ExecutionSettings.agent(workspace)).isNull();
    }
}
