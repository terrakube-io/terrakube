package io.terrakube.api.rs.hooks;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.repository.AgentRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.hooks.agent.AgentReferenceException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ExecutionAgentAssignment {
    private final ExecutionModeGuard guard;
    private final AgentRepository agents;

    public void validate(Organization organization, Agent agent) {
        ExecutionAgentValidation.validate(organization, agent);
        if (agent != null) {
            guard.lockOrganization(organization);
            if (agent.getId() == null || !agents.existsById(agent.getId())) {
                throw new AgentReferenceException("The selected agent pool no longer exists");
            }
        }
    }
}
