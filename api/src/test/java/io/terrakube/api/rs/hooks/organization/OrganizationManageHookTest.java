package io.terrakube.api.rs.hooks.organization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.junit.jupiter.api.Test;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.ChangeSpec;

import io.terrakube.api.plugin.execution.ExecutionModeGuard;
import io.terrakube.api.plugin.manage.OrganizationManageService;
import io.terrakube.api.plugin.scheduler.workspace.ScheduleWorkspaceMigrationService;
import io.terrakube.api.plugin.scheduler.workspace.WorkspaceMigrationPending;
import io.terrakube.api.plugin.softdelete.SoftDeleteService;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.Organization;

class OrganizationManageHookTest {

    private final OrganizationRepository organizationRepository = mock(OrganizationRepository.class);
    private final ProjectRepository projectRepository = mock(ProjectRepository.class);
    private final ScheduleWorkspaceMigrationService scheduleWorkspaceMigrationService = mock(
            ScheduleWorkspaceMigrationService.class);
    private final SoftDeleteService softDeleteService = mock(SoftDeleteService.class);
    private final ExecutionModeGuard executionModeGuard = mock(ExecutionModeGuard.class);
    private final WorkspaceMigrationPending workspaceMigrationPending = mock(WorkspaceMigrationPending.class);
    private final OrganizationManageHook hook = new OrganizationManageHook(
            mock(OrganizationManageService.class), softDeleteService, organizationRepository,
            projectRepository, scheduleWorkspaceMigrationService, workspaceMigrationPending,
            executionModeGuard);

    private static Organization organization(String name) {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName(name);
        return organization;
    }

    @Test
    void createRejectsNameThatDiffersOnlyByCase() {
        Organization created = organization("Acme");
        when(organizationRepository.existsByNameIgnoreCaseAndIdNot("Acme", created.getId())).thenReturn(true);

        assertThatThrownBy(() -> hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, created, null,
                Optional.empty()))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT.value()));
    }

    @Test
    void createAllowsNameWhenOnlyTheNewOrganizationMatches() {
        Organization created = organization("Acme");
        when(organizationRepository.existsByNameIgnoreCaseAndIdNot("Acme", created.getId())).thenReturn(false);

        assertThatCode(() -> hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, created, null,
                Optional.empty())).doesNotThrowAnyException();
    }

    @Test
    void renameRejectsNameThatDiffersOnlyByCase() {
        Organization renamed = organization("ACME");
        when(organizationRepository.existsByNameIgnoreCaseAndIdNot("ACME", renamed.getId())).thenReturn(true);

        assertThatThrownBy(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, renamed, null,
                Optional.of(new ChangeSpec(null, "name", "other", "ACME"))))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT.value()));
    }

    @Test
    void renameAllowsChangingTheCaseOfTheSameOrganization() {
        Organization renamed = organization("ACME");
        when(organizationRepository.existsByNameIgnoreCaseAndIdNot("ACME", renamed.getId())).thenReturn(false);

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, renamed, null,
                Optional.of(new ChangeSpec(null, "name", "acme", "ACME")))).doesNotThrowAnyException();
    }

    @Test
    void otherFieldUpdatesDoNotCheckTheName() {
        Organization organization = organization("Acme");

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "description", "old", "new")));

        verify(organizationRepository, never()).existsByNameIgnoreCaseAndIdNot(anyString(), any());
    }

    @Test
    void disablingStillDisablesTheOrganization() {
        Organization organization = organization("Acme");
        organization.setDisabled(true);

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "disabled", false, true)));

        verify(softDeleteService).disableOrganization(organization);
        verify(workspaceMigrationPending).clearOrganization(organization.getId());
        verify(organizationRepository, never()).existsByNameIgnoreCaseAndIdNot(anyString(), any());
    }

    @Test
    void updateWithoutChangeSpecDoesNothing() {
        Organization organization = organization("Acme");
        organization.setDisabled(true);

        hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null, Optional.empty());

        verify(organizationRepository, never()).existsByNameIgnoreCaseAndIdNot(anyString(), any());
        verify(softDeleteService, never()).disableOrganization(organization);
    }

    @Test
    void defaultProjectPrecommitAllowsNullOrBlankWithoutQueryingProjects() {
        Organization organization = organization("Acme");
        organization.setDefault_project_id("   ");

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", null, "   ")))).doesNotThrowAnyException();

        verify(projectRepository, never()).findOrganizationId(any());
    }

    @Test
    void defaultProjectPrecommitRejectsInvalidUuid() {
        Organization organization = organization("Acme");
        organization.setDefault_project_id("not-a-uuid");

        assertThatThrownBy(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", null, "not-a-uuid"))))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value()));
    }

    @Test
    void defaultProjectPrecommitRejectsProjectFromDifferentOrganization() {
        Organization organization = organization("Acme");
        Organization otherOrg = organization("Other");
        UUID projectId = UUID.randomUUID();
        organization.setDefault_project_id(projectId.toString());
        when(projectRepository.findOrganizationId(projectId)).thenReturn(Optional.of(otherOrg.getId()));

        assertThatThrownBy(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", null, projectId.toString()))))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value()));
    }

    @Test
    void defaultProjectPrecommitAllowsProjectInSameOrganization() {
        Organization organization = organization("Acme");
        UUID projectId = UUID.randomUUID();
        organization.setDefault_project_id(projectId.toString());
        when(projectRepository.findOrganizationId(projectId)).thenReturn(Optional.of(organization.getId()));

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", null, projectId.toString()))))
                .doesNotThrowAnyException();
        verify(executionModeGuard).lockOrganization(organization);
    }

    @Test
    void defaultProjectPostcommitTriggersMigrationWhenSet() {
        Organization organization = organization("Acme");
        String projectId = UUID.randomUUID().toString();
        organization.setDefault_project_id(projectId);

        hook.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", null, projectId)));

        verify(scheduleWorkspaceMigrationService).triggerWorkspaceMigration(
                organization.getId().toString(), projectId);
    }

    @Test
    void defaultProjectPostcommitDoesNotTriggerMigrationWhenCleared() {
        Organization organization = organization("Acme");
        organization.setDefault_project_id(null);

        hook.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, organization, null,
                Optional.of(new ChangeSpec(null, "default_project_id", "old-id", null)));

        verify(scheduleWorkspaceMigrationService, never()).triggerWorkspaceMigration(anyString(), anyString());
    }

    @Test
    void createPreflushRejectsInvalidCharactersAndOverlongNames() {
        Organization invalidChars = organization("acme:prod");
        assertThatThrownBy(() -> hook.execute(Operation.CREATE, TransactionPhase.PREFLUSH, invalidChars, null,
                Optional.empty()))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value()));

        Organization tooLong = organization("a".repeat(33));
        assertThatThrownBy(() -> hook.execute(Operation.CREATE, TransactionPhase.PREFLUSH, tooLong, null,
                Optional.empty()))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value()));
    }

    @Test
    void updatePreflushValidatesNameOnlyWhenNameChanges() {
        Organization invalidRename = organization("acme#prod");
        assertThatThrownBy(() -> hook.execute(Operation.UPDATE, TransactionPhase.PREFLUSH, invalidRename, null,
                Optional.of(new ChangeSpec(null, "name", "acme", "acme#prod"))))
                .isInstanceOfSatisfying(OrganizationManagementException.class,
                        error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value()));

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PREFLUSH, invalidRename, null,
                Optional.of(new ChangeSpec(null, "description", "old", "new"))))
                .doesNotThrowAnyException();
    }
}
