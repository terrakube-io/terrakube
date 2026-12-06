package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.agent.Agent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class AgentReferenceHook implements LifeCycleHook<Agent> {
    private final OrganizationRepository organizations;
    private final ProjectRepository projects;
    private final WorkspaceRepository workspaces;
    private final ExecutionModeGuard guard;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Agent agent, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (agent.getOrganization() != null) {
            guard.lockOrganization(agent.getOrganization());
        }
        if (organizations.existsByDefaultAgent(agent) || projects.existsByDefaultAgent(agent)
                || workspaces.countAllByAgentId(agent.getId().toString()) > 0) {
            throw new AgentReferenceException(
                    "This agent pool is referenced by an organization, project, or workspace; change those settings first");
        }
    }
}
