package io.terrakube.api.rs.hooks.workspace;

import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;

import io.terrakube.api.plugin.softdelete.SoftDeleteService;
import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.SshRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.validation.ResourceNameValidator;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.workspace.Workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@AllArgsConstructor
@Slf4j
public class WorkspaceManageHook implements LifeCycleHook<Workspace> {

    SoftDeleteService softDeleteService;
    WebhookService webhookService;
    WebhookRepository webhookRepository;
    GlobalVarRepository globalVarRepository;
    WorkspaceRepository workspaceRepository;
    ProjectRepository projectRepository;
    ExecutionModeGuard executionModeGuard;
    SshRepository sshRepository;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase, Workspace workspace, RequestScope requestScope,
            Optional<ChangeSpec> optional) {
        String organizationName = workspace.getOrganization() != null ? workspace.getOrganization().getName() : null;
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
            log.debug("Workspace validation hook for workspace {}/{}", organizationName, workspace.getName());
        } else {
            log.info("Workspace mutation hook for workspace {}/{}", organizationName, workspace.getName());
        }
        switch (operation) {
            case UPDATE:
                switch (transactionPhase) {
                    case PREFLUSH:
                        // An empty ChangeSpec means the hook was invoked without field-level change details;
                        // skip validation so unrelated updates on legacy workspace names are not rejected.
                        if (optional.isPresent() && "name".equals(optional.get().getFieldName())) {
                            validateWorkspaceName(workspace);
                        }
                        break;
                    case PRECOMMIT:
                        if (optional.isPresent()) {
                            String fieldName = optional.get().getFieldName();
                            if ("name".equals(fieldName)) {
                                validateWorkspaceNameConflict(workspace);
                            } else if ("source".equals(fieldName) || "agent".equals(fieldName) || "vcs".equals(fieldName) || "ssh".equals(fieldName) || "moduleSshKey".equals(fieldName) || "project".equals(fieldName) || "organization".equals(fieldName)) {
                                validateWorkspaceRelationships(workspace);
                            } else if ("globalRemoteState".equals(fieldName) || "projectRemoteState".equals(fieldName)) {
                                validateStateSharing(workspace);
                                if ("projectRemoteState".equals(fieldName)
                                        && !Boolean.TRUE.equals(optional.get().getOriginal())) {
                                    validateProjectForStateSharing(workspace);
                                }
                            } else if ("sharedIds".equals(fieldName)) {
                                validateNewSharedWorkspaces(workspace, (String) optional.get().getOriginal());
                            } else if ("deleted".equals(fieldName)) {
                                if (workspace.isDeleted()) {
                                    softDeleteService.disableWorkspaceSchedules(workspace);
                                    softDeleteService.syncSharedWebhookOfDeletedWorkspace(workspace);
                                }
                            }
                        } else {
                            validateWorkspaceNameConflict(workspace);
                            validateWorkspaceRelationships(workspace);
                            validateStateSharing(workspace);
                            if (workspace.isDeleted()) {
                                softDeleteService.disableWorkspaceSchedules(workspace);
                                softDeleteService.syncSharedWebhookOfDeletedWorkspace(workspace);
                            }
                        }
                        break;
                    default:
                        break;
                }
                break;
            case CREATE:
                switch (transactionPhase) {
                    case PREFLUSH:
                        validateWorkspaceName(workspace);
                        if (workspace.getProject() != null && workspace.getOrganization() != null
                                && workspace.getOrganization().getId() != null) {
                            executionModeGuard.lockOrganization(workspace.getOrganization());
                        }
                        break;
                    case PRECOMMIT:
                        validateWorkspaceNameConflict(workspace);
                        validateWorkspaceRelationships(workspace);
                        validateStateSharing(workspace);
                        validateProjectForStateSharing(workspace);
                        validateNewSharedWorkspaces(workspace, null);

                        if (workspace.getExecutionMode() == null) {
                            log.debug("setting default execution mode");
                            workspace.setExecutionMode(workspace.getOrganization().getExecutionMode());
                        }
                        break;

                    default:
                        break;
                }
                break;
            default:
                log.info("No hook define for this operation");
                break;
        }
    }

    private void validateStateSharing(Workspace workspace) {
        if (workspace.isGlobalRemoteState() && workspace.isProjectRemoteState()) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Organization-wide and project-wide state sharing cannot both be enabled");
        }
    }

    private void validateProjectForStateSharing(Workspace workspace) {
        if (workspace.isProjectRemoteState()
                && (workspace.getProject() == null || workspace.getProject().getId() == null)) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Project-wide state sharing requires the workspace to belong to a project");
        }
    }

    private void validateNewSharedWorkspaces(Workspace workspace, String originalSharedIds) {
        if (!workspace.isProjectRemoteState() || workspace.getProject() == null
                || workspace.getProject().getId() == null || workspace.getOrganization() == null
                || workspace.getOrganization().getId() == null) {
            return;
        }
        Set<String> addedIds = sharedIds(workspace.getSharedIds());
        addedIds.removeAll(sharedIds(originalSharedIds));
        if (addedIds.isEmpty()) {
            return;
        }
        boolean alreadyCovered = workspaceRepository.findAllByProject_Id(workspace.getProject().getId()).stream()
                .anyMatch(consumer -> consumer.getId() != null
                        && addedIds.contains(consumer.getId().toString().toLowerCase(Locale.ROOT))
                        && consumer.getOrganization() != null
                        && workspace.getOrganization().getId().equals(consumer.getOrganization().getId()));
        if (alreadyCovered) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "A workspace with project access cannot also be added individually");
        }
    }

    private Set<String> sharedIds(String value) {
        return Arrays.stream(value == null ? new String[0] : value.split(","))
                .map(id -> id.trim().toLowerCase(Locale.ROOT))
                .filter(id -> !id.isEmpty())
                .collect(Collectors.toSet());
    }

    private void validateWorkspaceName(Workspace workspace) {
        ResourceNameValidator.validateWorkspaceName(workspace.getName()).ifPresent(error -> {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(), error);
        });
    }

    private void validateWorkspaceNameConflict(Workspace workspace) {
        if (workspace.getOrganization() == null || workspace.getOrganization().getId() == null || workspace.getName() == null) {
            return;
        }
        UUID organizationId = workspace.getOrganization().getId();
        boolean conflict = workspace.getId() == null
                ? workspaceRepository.existsByOrganizationIdAndNameIgnoreCase(organizationId, workspace.getName())
                : workspaceRepository.existsByOrganizationIdAndNameIgnoreCaseAndIdNot(
                        organizationId, workspace.getName(), workspace.getId());
        if (conflict) {
            throw new WorkspaceManagementException(HttpStatus.CONFLICT.value(),
                    "A workspace named " + workspace.getName() + " already exists in this organization.");
        }
    }

    private void validateWorkspaceRelationships(Workspace workspace) {
        if (workspace.getOrganization() == null || workspace.getOrganization().getId() == null) {
            return;
        }
        UUID orgId = workspace.getOrganization().getId();
        if (!workspace.isInheritAgent() && workspace.getAgent() != null) {
            UUID agentOrgId = workspace.getAgent().getOrganization() != null
                    ? workspace.getAgent().getOrganization().getId()
                    : null;
            if (agentOrgId == null || !orgId.equals(agentOrgId)) {
                throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                        "Agent does not belong to the workspace organization");
            }
        }
        if (workspace.getVcs() != null) {
            UUID vcsOrgId = workspace.getVcs().getOrganization() != null
                    ? workspace.getVcs().getOrganization().getId()
                    : null;
            if (vcsOrgId == null || !orgId.equals(vcsOrgId)) {
                throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                        "VCS does not belong to the workspace organization");
            }
            if (!VcsApiUrlValidator.isAllowedGitSource(workspace.getVcs(), workspace.getSource())) {
                throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Workspace source does not match the VCS connection origin");
            }
        }
        if (workspace.getSsh() != null) {
            UUID sshOrgId = workspace.getSsh().getOrganization() != null
                    ? workspace.getSsh().getOrganization().getId()
                    : null;
            if (sshOrgId == null || !orgId.equals(sshOrgId)) {
                throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                        "SSH does not belong to the workspace organization");
            }
        }
        validateModuleSshKey(workspace, orgId);
        if (workspace.getProject() != null) {
            // Creation and project/organization changes lock before flush; unchanged assignments
            // cannot move across organizations while the workspace remains attached.
            UUID projectOrgId = projectRepository.findOrganizationId(workspace.getProject().getId()).orElse(null);
            if (projectOrgId == null || !orgId.equals(projectOrgId)) {
                throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                        "Project does not belong to the workspace organization");
            }
        }
    }

    private void validateModuleSshKey(Workspace workspace, UUID orgId) {
        String moduleSshKey = workspace.getModuleSshKey();
        if (moduleSshKey == null || moduleSshKey.isBlank()) {
            return;
        }
        UUID moduleSshUuid;
        try {
            moduleSshUuid = UUID.fromString(moduleSshKey.trim());
        } catch (IllegalArgumentException e) {
            throw new WorkspaceManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Invalid module SSH key identifier");
        }
        Optional<Ssh> ssh = sshRepository.findById(moduleSshUuid);
        UUID sshOrgId = ssh.map(Ssh::getOrganization).map(org -> org.getId()).orElse(null);
        if (sshOrgId == null || !orgId.equals(sshOrgId)) {
            throw new WorkspaceManagementException(HttpStatus.FORBIDDEN.value(),
                    "Module SSH key does not belong to the workspace organization");
        }
    }
}
