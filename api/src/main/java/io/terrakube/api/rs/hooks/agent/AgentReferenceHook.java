package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.agent.Agent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class AgentReferenceHook implements LifeCycleHook<Agent> {
    private final OrganizationRepository organizations;
    private final ProjectRepository projects;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Agent agent, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (organizations.existsByDefaultAgent(agent) || projects.existsByDefaultAgent(agent)) {
            throw new AgentReferenceException(
                    "This agent pool is an organization or project default; change those settings first");
        }
    }
}
