package io.terrakube.api.rs.agent;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.hooks.agent.AgentReferenceException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class AgentModeHook implements LifeCycleHook<Agent> {
    @Value("${io.terrakube.executor.pull.enabled:false}")
    private boolean enabled;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Agent agent, RequestScope scope,
                        Optional<ChangeSpec> changes) {
        if (agent.getDispatchMode() == null || agent.getMaxConcurrency() < 1) {
            throw new AgentReferenceException("Choose a dispatch mode and positive concurrency limit");
        }
        if (agent.getDispatchMode() == Agent.DispatchMode.PULL && (!enabled || agent.getUrl() != null)) {
            throw new AgentReferenceException("Pull agents require pull support and must omit the executor URL");
        }
    }
}
