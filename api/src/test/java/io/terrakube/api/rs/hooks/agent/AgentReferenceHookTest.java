package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.agent.Agent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentReferenceHookTest {
    @Mock
    private OrganizationRepository organizations;
    @Mock
    private ProjectRepository projects;
    @Mock
    private WorkspaceRepository workspaces;
    @Mock
    private ExecutionModeGuard guard;
    @Mock
    private org.springframework.jdbc.core.JdbcTemplate db;
    @InjectMocks
    private AgentReferenceHook hook;

    @Test
    void referencedPullPoolIsRejectedBeforeWritingCredentialsOrHistory() {
        Agent agent = new Agent();
        agent.setId(UUID.randomUUID());
        agent.setDispatchMode(Agent.DispatchMode.PULL);
        when(organizations.existsByDefaultAgent(agent)).thenReturn(true);
        assertThatCode(() -> hook.execute(LifeCycleHookBinding.Operation.DELETE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH, agent, null, Optional.empty()))
                .isInstanceOf(AgentReferenceException.class);
        verifyNoInteractions(db);
    }

    @Test
    void agentWithoutOrganizationCanBeDeleted() {
        Agent agent = new Agent();
        agent.setId(UUID.randomUUID());
        when(organizations.existsByDefaultAgent(agent)).thenReturn(false);
        when(projects.existsByDefaultAgent(agent)).thenReturn(false);
        when(workspaces.countAllByAgentId(agent.getId().toString())).thenReturn(0L);

        assertThatCode(() -> hook.execute(LifeCycleHookBinding.Operation.DELETE,
                LifeCycleHookBinding.TransactionPhase.PREFLUSH, agent, null, Optional.empty()))
                .doesNotThrowAnyException();
        verifyNoInteractions(guard);
    }
}
