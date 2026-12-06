package io.terrakube.api.plugin.migrate;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;

import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@AllArgsConstructor
public class MigrateService {

    private WorkspaceRepository workspaceRepository;
    private OrganizationRepository organizationRepository;
    private StorageTypeService storageService;
    private WorkspaceMigrationWriter migrationWriter;

    public boolean migrateWorkspace(String workspaceId, String organizationId) {
        log.info("Migrating workspace {} to organization {}", workspaceId, organizationId);

        // Find the Workspace
        Optional<Workspace> workspaceOptional = workspaceRepository.findById(UUID.fromString(workspaceId));
        if (workspaceOptional.isEmpty()) {
            log.error("Workspace {} not found", workspaceId);
            return false;
        }

        Workspace workspace = workspaceOptional.get();
        String originalOrg = workspace.getOrganization().getId().toString();

        if (originalOrg.equalsIgnoreCase(organizationId)) {
            log.warn("Workspace {} is already in organization {}", workspaceId, organizationId);
            return false;
        }

        // Check if workspace is locked or deleted
        if (workspace.isLocked() || workspace.isDeleted()) {
            log.error("Workspace {} is locked or deleted; cannot migrate", workspaceId);
            return false;
        }

        // Find the target Organization
        Optional<Organization> organizationOptional = organizationRepository.findById(UUID.fromString(organizationId));
        if (organizationOptional.isEmpty()) {
            log.error("Organization {} not found", organizationId);
            return false;
        }

        try {
            migrationWriter.move(workspace.getId(), workspace.getOrganization().getId(), organizationOptional.get().getId());
        } catch (WorkspaceManagementException e) {
            HttpStatus status = e.getStatus() == HttpStatus.CONFLICT.value()
                    ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST;
            throw new MigrationValidationException(e.getMessage(), e, status);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new MigrationValidationException(e.getMessage(), e);
        }
        log.info("Workspace {} successfully migrated to organization {}", workspaceId, organizationId);
        storageService.migrateToOrganization(originalOrg, workspaceId, organizationId);
        return true;

    }
}
