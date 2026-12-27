package io.terrakube.api.plugin.scheduler.workspace;

import io.terrakube.api.rs.Organization;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class WorkspaceMigrationPending {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.MANDATORY)
    public void replace(Organization organization) {
        String organizationId = organization.getId().toString();
        jdbc.update("delete from workspace_project_migration where organization_id = ? "
                        + "or workspace_id in (select id from workspace where organization_id = ?)",
                organizationId, organizationId);
        String projectId = organization.getDefault_project_id();
        if (projectId != null && !projectId.isBlank()) {
            jdbc.update("insert into workspace_project_migration (workspace_id, organization_id, project_id) "
                    + "select id, organization_id, ? from workspace "
                    + "where organization_id = ? and project_id is null and deleted = ?",
                    UUID.fromString(projectId).toString(), organizationId, false);
        }
    }

    public record Migration(UUID organizationId, UUID projectId) {}

    public List<Migration> migrations() {
        return jdbc.query("select distinct organization_id, project_id from workspace_project_migration",
                (rs, row) -> new Migration(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2))));
    }

    public List<UUID> workspaces(UUID organizationId, UUID projectId) {
        return jdbc.query("select workspace_id from workspace_project_migration "
                        + "where organization_id = ? and project_id = ?",
                (rs, row) -> UUID.fromString(rs.getString(1)), organizationId.toString(), projectId.toString());
    }

    public boolean contains(UUID workspaceId, UUID organizationId, UUID projectId) {
        Integer count = jdbc.queryForObject("select count(*) from workspace_project_migration "
                        + "where workspace_id = ? and organization_id = ? and project_id = ?",
                Integer.class, workspaceId.toString(), organizationId.toString(), projectId.toString());
        return count != null && count > 0;
    }

    public void complete(UUID workspaceId, UUID organizationId, UUID projectId) {
        jdbc.update("delete from workspace_project_migration where workspace_id = ? and organization_id = ? "
                        + "and project_id = ?", workspaceId.toString(), organizationId.toString(), projectId.toString());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void clearWorkspace(UUID workspaceId) {
        jdbc.update("delete from workspace_project_migration where workspace_id = ?", workspaceId.toString());
    }

    @Transactional
    public void clearMigration(UUID organizationId, UUID projectId) {
        jdbc.update("delete from workspace_project_migration where organization_id = ? and project_id = ?",
                organizationId.toString(), projectId.toString());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void clearOrganization(UUID organizationId) {
        jdbc.update("delete from workspace_project_migration where organization_id = ?", organizationId.toString());
    }
}
