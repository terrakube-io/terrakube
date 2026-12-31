package io.terrakube.api.plugin.module;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;

class ModuleSyncControllerTest {

    private final UUID moduleId = UUID.randomUUID();
    private final UUID organizationId = UUID.randomUUID();
    private ModuleRefreshTransactions transactions;
    private ModuleRefreshProperties properties;
    private ModuleRepository moduleRepository;
    private RepoWebhookSyncScheduler repoWebhookSyncScheduler;
    private ModuleSyncController controller;

    @BeforeEach
    void setUp() {
        transactions = mock(ModuleRefreshTransactions.class);
        properties = new ModuleRefreshProperties();
        moduleRepository = mock(ModuleRepository.class);
        repoWebhookSyncScheduler = mock(RepoWebhookSyncScheduler.class);
        controller = new ModuleSyncController(transactions, properties, moduleRepository, repoWebhookSyncScheduler);

        Organization organization = new Organization();
        organization.setId(organizationId);
        when(transactions.markDue(moduleId, organizationId)).thenReturn(OptionalLong.of(0));

        Module module = new Module();
        module.setSource("https://github.com/acme/network.git");
        module.setOrganization(organization);
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setOrganization(organization);
        module.setVcs(vcs);
        when(moduleRepository.findById(moduleId)).thenReturn(Optional.of(module));
    }

    @Test
    void syncOnlyMarksTheModuleDueWhenWebhooksAreDisabled() {
        controller.sync(organizationId.toString(), moduleId.toString());

        verify(transactions).markDue(moduleId, organizationId);
        verify(repoWebhookSyncScheduler, never()).scheduleSync(any(), any());
    }

    @Test
    void rejectedSyncDoesNotReturnARevisionOrScheduleAWebhook() {
        properties.getWebhook().setEnabled(true);
        when(transactions.markDue(moduleId, organizationId)).thenReturn(OptionalLong.empty());

        var response = controller.sync(organizationId.toString(), moduleId.toString());

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isNull();
        verify(moduleRepository, never()).findById(any());
        verify(repoWebhookSyncScheduler, never()).scheduleSync(any(), any());
    }

    @Test
    void syncRegistersTheRepositoryWebhookWhenEnabled() {
        properties.getWebhook().setEnabled(true);

        controller.sync(organizationId.toString(), moduleId.toString());

        verify(transactions).markDue(moduleId, organizationId);
        verify(repoWebhookSyncScheduler).scheduleSync("https://github.com/acme/network", null);
    }

    @Test
    void syncDoesNotRegisterWebhookWhenVcsBelongsToAnotherOrganization() {
        properties.getWebhook().setEnabled(true);
        Organization orgA = new Organization();
        orgA.setId(organizationId);
        Organization orgB = new Organization();
        orgB.setId(UUID.randomUUID());

        Module module = new Module();
        module.setSource("https://github.com/acme/network.git");
        module.setOrganization(orgA);
        Vcs foreignVcs = new Vcs();
        foreignVcs.setVcsType(VcsType.GITHUB);
        foreignVcs.setOrganization(orgB);
        module.setVcs(foreignVcs);
        when(moduleRepository.findById(moduleId)).thenReturn(Optional.of(module));

        controller.sync(organizationId.toString(), moduleId.toString());

        verify(transactions).markDue(moduleId, organizationId);
        verify(repoWebhookSyncScheduler, never()).scheduleSync(any(), any());
    }
}
