package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService;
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
    private final org.springframework.jdbc.core.JdbcTemplate db;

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
        if (agent.getDispatchMode() == Agent.DispatchMode.PULL) {
            String id = agent.getId().toString();
            if (!PullExecutorService.lockAgent(db, id)) {
                throw new AgentReferenceException("Pull agent changed during deletion");
            }
            db.update("update pull_authority set enrollment=null where agent_id=?", id);
            db.update("update pull_runner set runner_state='REVOKED',poll_until=0 where agent_id=?", id);
            if (db.queryForObject("select count(*) from pull_assignment where agent_id=? and phase in ('OFFERED','ACCEPTED','ORPHANED')",
                    Integer.class, id) != 0) {
                throw new AgentReferenceException("Reconcile outstanding assignments before removing this agent");
            }
            db.update("delete from pull_assignment where agent_id=?", id);
            db.update("delete from pull_runner where agent_id=?", id);
            db.update("delete from pull_authority where agent_id=?", id);
        }
    }
}
