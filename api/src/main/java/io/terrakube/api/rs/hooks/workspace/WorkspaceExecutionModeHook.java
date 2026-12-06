package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.hibernate.Hibernate;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class WorkspaceExecutionModeHook implements LifeCycleHook<Workspace> {
    private final ExecutionModeGuard guard;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Workspace workspace, RequestScope scope,
            Optional<ChangeSpec> changes) {
        guard.lockOrganization(workspace.getOrganization());
        // Read the persisted snapshot without triggering a Hibernate flush. A single atomic update can
        // change project, inheritance, and explicit mode together, so one field's ChangeSpec is insufficient.
        ExecutionMode before = jdbc.queryForObject(
                "select w.execution_mode, w.inherit_execution_mode, p.default_execution_mode, o.execution_mode "
                        + "from workspace w left join project p on p.id = w.project_id "
                        + "left join organization o on o.id = w.organization_id where w.id = ?",
                (rs, row) -> rs.getBoolean(2) ? inheritedMode(rs.getString(3), rs.getString(4))
                        : mode(rs.getString(1)), workspace.getId().toString());
        ExecutionMode after;
        if (workspace.isInheritExecutionMode()) {
            Project project = workspace.getProject();
            String projectMode = project == null ? null : currentProjectMode(project, scope);
            after = inheritedMode(projectMode, guard.currentMode(workspace.getOrganization()).name());
        } else {
            after = workspace.getExecutionMode() == null ? ExecutionMode.remote : workspace.getExecutionMode();
        }
        if (before != after) {
            guard.ensureNoActiveWorkspaceRuns(workspace, scope);
        }
        String beforeAgent = jdbc.queryForObject(
                "select case when w.inherit_agent = ? then w.agent_id "
                        + "when p.id is not null and p.inherit_agent = ? then p.default_agent_id "
                        + "else o.default_agent_id end "
                        + "from workspace w left join project p on p.id = w.project_id "
                        + "left join organization o on o.id = w.organization_id where w.id = ?",
                String.class, false, false, workspace.getId().toString());
        UUID afterAgent = currentAgent(workspace, scope);
        if (!Objects.equals(beforeAgent == null ? null : UUID.fromString(beforeAgent), afterAgent)) {
            guard.workspaceAgentChange(workspace, scope);
        }
    }

    private UUID currentAgent(Workspace workspace, RequestScope scope) {
        if (!workspace.isInheritAgent()) {
            return agentId(workspace.getAgent());
        }
        Project project = workspace.getProject();
        if (project != null) {
            Project managed = Hibernate.unproxy(project, Project.class);
            EntityEntry entry = entityManager.unwrap(SessionImplementor.class)
                    .getPersistenceContextInternal().getEntry(managed);
            if (entry == null && scope instanceof com.yahoo.elide.core.RequestScope request
                    && request.isNewResource(managed)) {
                return managed.isInheritAgent() ? currentOrganizationAgent(workspace.getOrganization())
                        : agentId(managed.getDefaultAgent());
            }
            if (entry == null || entry.getStatus() == Status.DELETED || entry.getStatus() == Status.GONE) {
                throw new IllegalStateException("The selected project is not managed or has been deleted");
            }
            if (!entry.isExistsInDatabase()) {
                return managed.isInheritAgent() ? currentOrganizationAgent(workspace.getOrganization())
                        : agentId(managed.getDefaultAgent());
            }
            ProjectAgent persisted = jdbc.queryForObject(
                    "select inherit_agent, default_agent_id from project where id = ?",
                    (rs, row) -> new ProjectAgent(rs.getBoolean(1), rs.getString(2)),
                    managed.getId().toString());
            boolean inherit = entry.getLoadedState() != null
                    && !Objects.equals(managed.isInheritAgent(), entry.getLoadedValue("inheritAgent"))
                    ? managed.isInheritAgent() : persisted.inherit();
            UUID current = agentId(managed.getDefaultAgent());
            UUID loaded = entry.getLoadedState() == null ? current : agentId((Agent) entry.getLoadedValue("defaultAgent"));
            UUID selected = !Objects.equals(current, loaded) ? current
                    : persisted.agentId() == null ? null : UUID.fromString(persisted.agentId());
            return inherit ? currentOrganizationAgent(workspace.getOrganization()) : selected;
        }
        return currentOrganizationAgent(workspace.getOrganization());
    }

    private UUID currentOrganizationAgent(Organization organization) {
        Organization managed = Hibernate.unproxy(organization, Organization.class);
        EntityEntry entry = entityManager.unwrap(SessionImplementor.class)
                .getPersistenceContextInternal().getEntry(managed);
        if (entry == null || entry.getStatus() == Status.DELETED || entry.getStatus() == Status.GONE) {
            throw new IllegalStateException("The organization is not managed or has been deleted");
        }
        if (!entry.isExistsInDatabase() || (entry.getLoadedState() != null
                && !Objects.equals(agentId(managed.getDefaultAgent()), agentId((Agent) entry.getLoadedValue("defaultAgent"))))) {
            return agentId(managed.getDefaultAgent());
        }
        String id = jdbc.queryForObject("select default_agent_id from organization where id = ?",
                String.class, managed.getId().toString());
        return id == null ? null : UUID.fromString(id);
    }

    private static UUID agentId(Agent agent) {
        return agent == null ? null : agent.getId();
    }

    private record ProjectAgent(boolean inherit, String agentId) {}

    private String currentProjectMode(Project project, RequestScope scope) {
        Project managed = Hibernate.unproxy(project, Project.class);
        EntityEntry entry = entityManager.unwrap(SessionImplementor.class)
                .getPersistenceContextInternal().getEntry(managed);
        if (entry == null && scope instanceof com.yahoo.elide.core.RequestScope request
                && request.isNewResource(managed)) {
            return managed.getDefaultExecutionMode();
        }
        if (entry == null || entry.getStatus() == Status.DELETED || entry.getStatus() == Status.GONE) {
            throw new IllegalStateException("The selected project is not managed or has been deleted");
        }
        String current = managed.getDefaultExecutionMode();
        // Preserve unflushed local changes, but read unchanged entities from the database after locking
        // the organization: they may have been loaded before another transaction committed.
        if (!entry.isExistsInDatabase() || (entry.getLoadedState() != null
                && !Objects.equals(current, entry.getLoadedValue("defaultExecutionMode")))) {
            return current;
        }
        return jdbc.queryForObject("select default_execution_mode from project where id = ?",
                String.class, managed.getId().toString());
    }

    private static ExecutionMode inheritedMode(String projectMode, String organizationMode) {
        return mode(projectMode == null ? organizationMode : projectMode);
    }

    private static ExecutionMode mode(String value) {
        return value == null ? ExecutionMode.remote : ExecutionMode.valueOf(value);
    }
}
