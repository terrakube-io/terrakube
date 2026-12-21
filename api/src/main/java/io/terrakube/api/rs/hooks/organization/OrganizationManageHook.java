package io.terrakube.api.rs.hooks.organization;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.scheduler.workspace.ScheduleWorkspaceMigrationService;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceMigrationPending;
import io.terrakube.api.repository.ProjectRepository;
import org.springframework.http.HttpStatus;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.api.plugin.manage.OrganizationManageService;
import io.terrakube.api.plugin.softdelete.SoftDeleteService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.validation.ResourceNameValidator;

import java.util.Optional;
import java.util.UUID;

@AllArgsConstructor
@Slf4j
public class OrganizationManageHook implements LifeCycleHook<Organization> {

    OrganizationManageService organizationManageService;

    SoftDeleteService softDeleteService;

    OrganizationRepository organizationRepository;

    ProjectRepository projectRepository;

    ScheduleWorkspaceMigrationService scheduleWorkspaceMigrationService;

    WorkspaceMigrationPending workspaceMigrationPending;

    ExecutionModeGuard executionModeGuard;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase transactionPhase, Organization organization, RequestScope requestScope, Optional<ChangeSpec> optional) {
        log.info("OrganizationManageHook {}", organization.getId());
            switch (operation) {
                case CREATE:
                    switch (transactionPhase) {
                        case PREFLUSH:
                            validateOrganizationName(organization);
                            break;
                        case PRECOMMIT:
                            validateOrganizationNameConflict(organization);
                            break;
                        case POSTCOMMIT:
                            try {
                                organizationManageService.postCreationSetup(organization);
                            } catch (Exception e) {
                                log.error("postCreationSetup failed for organization {}", organization.getId(), e);
                                throw e;
                            }
                            break;
                        default:
                            break;
                    }
                    break;
                case UPDATE:
                    if (optional.isPresent()) {
                        String fieldName = optional.get().getFieldName();
                        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
                            if ("name".equals(fieldName)) {
                                validateOrganizationName(organization);
                            }
                        } else if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PRECOMMIT) {
                            if ("name".equals(fieldName)) {
                                validateOrganizationNameConflict(organization);
                            } else if ("disabled".equals(fieldName) && organization.isDisabled()) {
                                softDeleteService.disableOrganization(organization);
                                workspaceMigrationPending.clearOrganization(organization.getId());
                            } else if ("default_project_id".equals(fieldName)) {
                                executionModeGuard.lockOrganization(organization);
                                validateDefaultProject(organization);
                                workspaceMigrationPending.replace(organization);
                            }
                        } else if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
                            if ("default_project_id".equals(fieldName)
                                    && organization.getDefault_project_id() != null
                                    && !organization.getDefault_project_id().isBlank()) {
                                scheduleWorkspaceMigrationService.triggerWorkspaceMigration(
                                        organization.getId().toString(),
                                        organization.getDefault_project_id()
                                );
                            }
                        }
                    }
                    break;
                default:
                    log.info("Not supported");
                    break;
            }

    }

    private void validateDefaultProject(Organization organization) {
        String defaultProjectId = organization.getDefault_project_id();
        if (defaultProjectId == null || defaultProjectId.isBlank()) {
            return;
        }

        UUID projectUuid;
        try {
            projectUuid = UUID.fromString(defaultProjectId);
        } catch (IllegalArgumentException e) {
            throw new OrganizationManagementException(HttpStatus.BAD_REQUEST.value(), "The provided default project id is not valid.");
        }

        if (projectRepository.findOrganizationId(projectUuid).filter(organization.getId()::equals).isEmpty()) {
            throw new OrganizationManagementException(HttpStatus.BAD_REQUEST.value(), "The provided default project id is not valid for this organization.");
        }
    }

    private void validateOrganizationName(Organization organization) {
        ResourceNameValidator.validateOrganizationName(organization.getName()).ifPresent(error -> {
            throw new OrganizationManagementException(HttpStatus.BAD_REQUEST.value(), error);
        });
    }

    private void validateOrganizationNameConflict(Organization organization) {
        if (organization.getName() == null) {
            return;
        }
        boolean conflict = organization.getId() == null
                ? organizationRepository.existsByNameIgnoreCase(organization.getName())
                : organizationRepository.existsByNameIgnoreCaseAndIdNot(organization.getName(), organization.getId());
        if (conflict) {
            throw new OrganizationManagementException(HttpStatus.CONFLICT.value(),
                    "An organization named " + organization.getName() + " already exists.");
        }
    }
}
