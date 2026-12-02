package io.terrakube.api.rs.hooks.webhook;

import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.webhook.WebhookEvent;
import io.terrakube.api.rs.workspace.Workspace;
import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.RequestScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WebhookManageHookTest {

    @Mock
    WebhookService webhookService;

    @Mock
    GitHubWebhookService gitHubWebhookService;

    @Mock
    GitLabWebhookService gitLabWebhookService;

    @Mock
    AzDevOpsWebhookService azDevOpsWebhookService;

    @Mock
    BitBucketWebhookService bitBucketWebhookService;

    @Mock
    RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    @Spy
    WebhookProperties webhookProperties = new WebhookProperties();

    @InjectMocks
    WebhookManageHook subject;

    @Mock
    RequestScope requestScope;

    @BeforeEach
    void setUp() {
        webhookProperties.getV1().setDisabled(false);
        org.mockito.Mockito.lenient().when(gitHubWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        org.mockito.Mockito.lenient().when(gitLabWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        org.mockito.Mockito.lenient().when(azDevOpsWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        org.mockito.Mockito.lenient().when(bitBucketWebhookService.deleteWebhook(any(), any())).thenReturn(true);
    }

    @Test
    void webhookPropertiesDefaultsV1DisabledToTrue() {
        assertTrue(new WebhookProperties().getV1().isDisabled());
        assertTrue(new WebhookProperties().getV1().isMigrationOnStartup());
    }

    @Test
    void execute_migrationV2_precommitRemovesV1WebhookButDoesNotSyncYet() {
        // The v1-hook cleanup is workspace-specific and stays synchronous in
        // PRECOMMIT; the shared-repo sync must NOT happen here, since the
        // workspace's migrated Webhook row isn't durably committed yet for
        // the (eventually async) job to see.
        Workspace workspace = new Workspace();
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);
        webhook.setRemoteHookId("v1-hook-id");

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty());

        verify(gitHubWebhookService).deleteWebhook(workspace, "v1-hook-id");
        assertNull(webhook.getRemoteHookId());
        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void execute_migrationV2_postcommitSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"));
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/owner/repo", "11111111-1111-1111-1111-111111111111");
    }

    // Covers a real bug found via live UI testing: reverting the last
    // migrated-v2 workspace on a shared repo left the shared RepoWebhook
    // permanently orphaned — both the DB row and the live GitHub webhook —
    // because POSTCOMMIT only scheduled a sync when the entity was *still*
    // migratedV2 after the update. A revert (migratedV2 true -> false) needs
    // the same sync scheduled, so the job can notice this workspace no
    // longer shares the repo and clean up if it was the last one.
    @Test
    void execute_revertFromMigratedV2_postcommitStillSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("33333333-3333-3333-3333-333333333333"));
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/owner/repo", "33333333-3333-3333-3333-333333333333");
    }

    @Test
    void execute_nonSharedProvider_postcommitDoesNotScheduleSync() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.PUBLIC);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void execute_bitbucket_migrationV2_precommitDeletesV1HookAndPostcommitSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("55555555-5555-5555-5555-555555555555"));
        workspace.setSource("https://bitbucket.org/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.BITBUCKET);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);
        webhook.setRemoteHookId("bb-v1-hook-id");

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty());
        verify(bitBucketWebhookService).deleteWebhook(workspace, "bb-v1-hook-id");
        assertNull(webhook.getRemoteHookId());
        verifyNoInteractions(repoWebhookSyncScheduler);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());
        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://bitbucket.org/owner/repo", "55555555-5555-5555-5555-555555555555");
    }

    @Test
    void execute_gitlab_postcommitSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("44444444-4444-4444-4444-444444444444"));
        workspace.setSource("https://gitlab.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITLAB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://gitlab.com/owner/repo", "44444444-4444-4444-4444-444444444444");
    }

    @Test
    void execute_gitlab_migrationV2_precommitRemovesV1WebhookButDoesNotSyncYet() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://gitlab.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITLAB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);
        webhook.setRemoteHookId("gl-v1-hook-id");

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty());

        verify(gitLabWebhookService).deleteWebhook(workspace, "gl-v1-hook-id");
        verifyNoInteractions(gitHubWebhookService);
        assertNull(webhook.getRemoteHookId());
        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void execute_azureSpMi_migrationV2_precommitRemovesV1WebhookButDoesNotSyncYet() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://dev.azure.com/org/proj/_git/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.AZURE_SP_MI);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);
        webhook.setRemoteHookId("sub-v1-hook-id");

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty());

        verify(azDevOpsWebhookService).deleteWebhook(workspace, "sub-v1-hook-id");
        verifyNoInteractions(gitHubWebhookService);
        verifyNoInteractions(gitLabWebhookService);
        assertNull(webhook.getRemoteHookId());
        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void execute_azureSpMi_postcommitSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("55555555-5555-5555-5555-555555555555"));
        workspace.setSource("https://dev.azure.com/org/proj/_git/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.AZURE_SP_MI);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);

        subject.execute(Operation.UPDATE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://dev.azure.com/org/proj/repo", "55555555-5555-5555-5555-555555555555");
    }

    @Test
    void execute_delete_migratedV2_postcommitSchedulesSync() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("22222222-2222-2222-2222-222222222222"));
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(true);

        subject.execute(Operation.DELETE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/owner/repo", "22222222-2222-2222-2222-222222222222");
        verify(webhookService, never()).deleteWorkspaceWebhook(any());
    }

    @Test
    void execute_delete_notMigratedV2_deletesWorkspaceWebhookDirectly() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://github.com/owner/repo");

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);

        subject.execute(Operation.DELETE, TransactionPhase.POSTCOMMIT, webhook, requestScope, Optional.empty());

        verify(webhookService).deleteWorkspaceWebhook(webhook);
        verifyNoInteractions(repoWebhookSyncScheduler);
    }

    @Test
    void execute_forbiddenWithoutPrWorkflow_reportsWebhookPermissionOnly() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        WebhookEvent event = new WebhookEvent();
        event.setPrWorkflowEnabled(false);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setEvents(List.of(event));

        doThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN))
                .when(webhookService).createOrUpdateWorkspaceWebhook(webhook);

        WebhookManagementException exception = assertThrows(WebhookManagementException.class,
                () -> subject.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty()));

        assertEquals(424, exception.getStatus());
        assertTrue(exception.getMessage().contains("'Webhooks: write' permission"));
        assertTrue(!exception.getMessage().contains("Pull requests"));
    }

    @Test
    void execute_forbiddenWithPrWorkflow_reportsPullRequestPermissionToo() {
        Workspace workspace = new Workspace();
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        WebhookEvent event = new WebhookEvent();
        event.setPrWorkflowEnabled(true);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setEvents(List.of(event));

        doThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN))
                .when(webhookService).createOrUpdateWorkspaceWebhook(webhook);

        WebhookManagementException exception = assertThrows(WebhookManagementException.class,
                () -> subject.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty()));

        assertEquals(424, exception.getStatus());
        assertTrue(exception.getMessage().contains("'Pull requests: write' permission"));
    }

    @Test
    void execute_create_whenV1Disabled_forcesMigratedV2True() {
        webhookProperties.getV1().setDisabled(true);

        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("66666666-6666-6666-6666-666666666666"));
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);

        subject.execute(Operation.CREATE, TransactionPhase.PRECOMMIT, webhook, requestScope, Optional.empty());

        assertTrue(webhook.isMigratedV2());
        verify(webhookService, never()).createOrUpdateWorkspaceWebhook(any());
    }

    @Test
    void execute_update_whenV1Disabled_rejectsUnmigratedV1WebhookUpdate() {
        webhookProperties.getV1().setDisabled(true);

        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("77777777-7777-7777-7777-777777777777"));
        workspace.setSource("https://bitbucket.org/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.BITBUCKET);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(false);

        WebhookManagementException exception = org.junit.jupiter.api.Assertions.assertThrows(
                WebhookManagementException.class,
                () -> subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, webhook, requestScope,
                        Optional.empty()));

        assertEquals(400, exception.getStatus());
        assertTrue(exception.getMessage().contains("migrate this webhook to the shared v2 webhook first"));
        verify(webhookService, never()).createOrUpdateWorkspaceWebhook(any());
    }

    @Test
    void execute_update_migratedV2_preservesRemoteHookIdOnUnconfirmedOrFailedDelete() {
        Workspace workspace = new Workspace();
        workspace.setId(java.util.UUID.fromString("88888888-8888-8888-8888-888888888888"));
        workspace.setSource("https://github.com/owner/repo");
        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        workspace.setVcs(vcs);

        Webhook unconfirmed = new Webhook();
        unconfirmed.setWorkspace(workspace);
        unconfirmed.setMigratedV2(true);
        unconfirmed.setRemoteHookId("hook-false");
        when(gitHubWebhookService.deleteWebhook(workspace, "hook-false")).thenReturn(false);

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, unconfirmed, requestScope, Optional.empty());
        assertEquals("hook-false", unconfirmed.getRemoteHookId());

        Webhook throwing = new Webhook();
        throwing.setWorkspace(workspace);
        throwing.setMigratedV2(true);
        throwing.setRemoteHookId("hook-403");
        when(gitHubWebhookService.deleteWebhook(workspace, "hook-403"))
                .thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.FORBIDDEN, "Forbidden",
                        org.springframework.http.HttpHeaders.EMPTY, new byte[0], java.nio.charset.StandardCharsets.UTF_8));

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, throwing, requestScope, Optional.empty());
        assertEquals("hook-403", throwing.getRemoteHookId());

        Webhook confirmed = new Webhook();
        confirmed.setWorkspace(workspace);
        confirmed.setMigratedV2(true);
        confirmed.setRemoteHookId("hook-ok");
        when(gitHubWebhookService.deleteWebhook(workspace, "hook-ok")).thenReturn(true);

        subject.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, confirmed, requestScope, Optional.empty());
        assertEquals(null, confirmed.getRemoteHookId());
    }
}
