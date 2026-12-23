package io.terrakube.api.rs.hooks.module;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.Scheduler;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.ChangeSpec;

import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;

class ModuleManageHookTest {

    private static final String REPO = "https://github.com/acme/network";

    private RepoWebhookSyncScheduler repoWebhookSyncScheduler;
    private ModuleRefreshProperties properties;
    private GitHubTokenService gitHubTokenService;
    private ModuleManageHook hook;

    @BeforeEach
    void setUp() {
        repoWebhookSyncScheduler = mock(RepoWebhookSyncScheduler.class);
        properties = new ModuleRefreshProperties();
        gitHubTokenService = mock(GitHubTokenService.class);
        hook = new ModuleManageHook(mock(Scheduler.class), gitHubTokenService, mock(ModuleRepository.class),
                repoWebhookSyncScheduler, properties);
    }

    private static Module module(VcsType vcsType) {
        Module module = new Module();
        module.setName("network");
        module.setProvider("aws");
        module.setSource(REPO + ".git");
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("acme");
        module.setOrganization(organization);
        if (vcsType != null) {
            Vcs vcs = new Vcs();
            vcs.setVcsType(vcsType);
            vcs.setOrganization(organization);
            module.setVcs(vcs);
        }
        return module;
    }

    @Test
    void createDoesNotTouchWebhooksWhenDisabled() {
        hook.execute(Operation.CREATE, TransactionPhase.POSTCOMMIT, module(VcsType.GITHUB), null, Optional.empty());

        verify(repoWebhookSyncScheduler, never()).scheduleSync(anyString(), any());
    }

    @Test
    void createSyncsTheRepositoryWebhookWhenEnabled() {
        properties.getWebhook().setEnabled(true);

        hook.execute(Operation.CREATE, TransactionPhase.POSTCOMMIT, module(VcsType.GITHUB), null, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(REPO, null);
    }

    @Test
    void modulesWithoutASupportedConnectionKeepPolling() {
        properties.getWebhook().setEnabled(true);

        hook.execute(Operation.CREATE, TransactionPhase.POSTCOMMIT, module(VcsType.PUBLIC), null, Optional.empty());
        hook.execute(Operation.CREATE, TransactionPhase.POSTCOMMIT, module(null), null, Optional.empty());

        verify(repoWebhookSyncScheduler, never()).scheduleSync(anyString(), any());
    }

    @Test
    void sourceChangeSyncsTheOldAndTheNewRepository() {
        properties.getWebhook().setEnabled(true);
        ChangeSpec change = mock(ChangeSpec.class);
        when(change.getFieldName()).thenReturn("source");
        when(change.getOriginal()).thenReturn("https://github.com/acme/old-network.git");

        hook.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, module(VcsType.GITHUB), null, Optional.of(change));

        verify(repoWebhookSyncScheduler).scheduleSync(REPO, null);
        verify(repoWebhookSyncScheduler).scheduleSync("https://github.com/acme/old-network", null);
    }

    @Test
    void updateDoesNotTouchWebhooksWhenDisabled() {
        ChangeSpec change = mock(ChangeSpec.class);

        hook.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, module(VcsType.GITHUB), null, Optional.of(change));

        verify(repoWebhookSyncScheduler, never()).scheduleSync(anyString(), any());
    }

    @Test
    void deleteSyncsAfterTheCommitWhenEnabled() {
        properties.getWebhook().setEnabled(true);

        hook.execute(Operation.DELETE, TransactionPhase.POSTCOMMIT, module(VcsType.GITLAB), null, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(REPO, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/../../etc", "modules/../..", "..", "\\modules\\vpc", "/modules/..\\..", "/modules/\0evil"})
    void folderOutsideTheRepositoryIsRejectedOnCreateAndUpdate(String folder) {
        Module module = module(VcsType.GITHUB);
        module.setFolder(folder);

        ModuleManagementException createEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.BAD_REQUEST.value(), createEx.getStatus());

        ModuleManagementException updateEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.BAD_REQUEST.value(), updateEx.getStatus());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"/modules/vpc", "modules/vpc", "/"})
    void validFolderIsAcceptedOnCreateAndUpdate(String folder) {
        Module module = module(null);
        module.setFolder(folder);

        assertDoesNotThrow(() ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertDoesNotThrow(() ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
    }

    @Test
    void createRejectsSourceOutsideTheVcsHost() {
        Module module = module(VcsType.GITHUB);
        module.getVcs().setConnectionType(VcsConnectionType.STANDALONE);
        module.setSource("https://attacker.example.com/acme/network.git");

        ModuleManagementException ex = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));

        assertEquals(HttpStatus.BAD_REQUEST.value(), ex.getStatus());
        verifyNoInteractions(gitHubTokenService);
    }

    @Test
    void updateRejectsSourceOutsideTheVcsHost() {
        Module module = module(VcsType.GITHUB);
        module.setSource("https://attacker.example.com/acme/network.git");

        ModuleManagementException ex = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));

        assertEquals(HttpStatus.BAD_REQUEST.value(), ex.getStatus());
    }

    @Test
    void createAcceptsSourceOnTheVcsHost() {
        Module module = module(VcsType.GITHUB);
        module.setFolder("/modules/vpc");

        assertDoesNotThrow(() ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
    }

    @Test
    void publicModuleSourceIsNotHostChecked() {
        Module module = module(null);
        module.setSource("https://gitlab.example.com/acme/network.git");

        assertDoesNotThrow(() ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
    }

    @Test
    void rejectsForeignOrgVcsAndSshOnCreateAndUpdate() {
        Module module = module(VcsType.GITHUB);
        Organization otherOrg = new Organization();
        otherOrg.setId(UUID.randomUUID());
        module.getVcs().setOrganization(otherOrg);

        ModuleManagementException createVcsEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), createVcsEx.getStatus());
        verifyNoInteractions(gitHubTokenService);

        ModuleManagementException updateVcsEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), updateVcsEx.getStatus());

        module.setVcs(null);
        Ssh foreignSsh = new Ssh();
        foreignSsh.setId(UUID.randomUUID());
        foreignSsh.setOrganization(otherOrg);
        module.setSsh(foreignSsh);

        ModuleManagementException createSshEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), createSshEx.getStatus());

        ModuleManagementException updateSshEx = assertThrows(ModuleManagementException.class, () ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), updateSshEx.getStatus());

        Ssh sameOrgSsh = new Ssh();
        sameOrgSsh.setId(UUID.randomUUID());
        sameOrgSsh.setOrganization(module.getOrganization());
        module.setSsh(sameOrgSsh);
        assertDoesNotThrow(() ->
                hook.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
        assertDoesNotThrow(() ->
                hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, module, null, Optional.empty()));
    }
}
