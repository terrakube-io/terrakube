package io.terrakube.api.plugin.scheduler.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.Workspace;

class WebhookV1ToV2MigrationServiceTest {

    private WebhookV1ToV2MigrationTransactions transactions;
    private GitHubWebhookService gitHubWebhookService;
    private GitLabWebhookService gitLabWebhookService;
    private AzDevOpsWebhookService azDevOpsWebhookService;
    private BitBucketWebhookService bitBucketWebhookService;
    private RepoWebhookSyncScheduler repoWebhookSyncScheduler;
    private WebhookV1ToV2MigrationService service;

    @BeforeEach
    void setUp() {
        transactions = mock(WebhookV1ToV2MigrationTransactions.class);
        gitHubWebhookService = mock(GitHubWebhookService.class);
        gitLabWebhookService = mock(GitLabWebhookService.class);
        azDevOpsWebhookService = mock(AzDevOpsWebhookService.class);
        bitBucketWebhookService = mock(BitBucketWebhookService.class);
        repoWebhookSyncScheduler = mock(RepoWebhookSyncScheduler.class);
        service = new WebhookV1ToV2MigrationService(
                transactions,
                gitHubWebhookService,
                gitLabWebhookService,
                azDevOpsWebhookService,
                bitBucketWebhookService,
                repoWebhookSyncScheduler);
        when(transactions.findMigratedWebhooksNeedingRetry(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of());
    }

    @Test
    void migrateAllUnmigrated_returnsZeroSummaryWhenAlreadyMigrated() {
        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of());

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(0, 0, 0), summary);
        verifyNoInteractions(gitHubWebhookService, gitLabWebhookService, azDevOpsWebhookService,
                bitBucketWebhookService, repoWebhookSyncScheduler);
        verify(transactions, never()).markMigrated(any());
    }

    @Test
    void migrateAllUnmigrated_groupsByRepoMarksAllFirstAndConfirmsV1Deletes() {
        Webhook gh1 = webhookFor(VcsType.GITHUB, "https://github.com/acme/infra.git", "gh-1");
        Webhook gh2 = webhookFor(VcsType.GITHUB, "https://github.com/acme/infra", "gh-2");
        Webhook gl = webhookFor(VcsType.GITLAB, "https://gitlab.com/acme/infra.git", "gl-1");
        Webhook az = webhookFor(VcsType.AZURE_DEVOPS, "https://dev.azure.com/org/proj/_git/repo", "az-1");
        Webhook bb = webhookFor(VcsType.BITBUCKET, "https://bitbucket.org/acme/infra.git", "{bb-1}");

        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of(gh1, gh2, gl, az, bb));
        when(transactions.markMigrated(any())).thenReturn(true);
        when(gitHubWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        when(gitLabWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        when(azDevOpsWebhookService.deleteWebhook(any(), any())).thenReturn(true);
        when(bitBucketWebhookService.deleteWebhook(any(), any())).thenReturn(true);

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(5, 0, 0), summary);

        // Second-pass v1 cleanup runs after every repository group has had its shared v2 sync scheduled.
        InOrder twoPassOrder = inOrder(repoWebhookSyncScheduler, gitHubWebhookService, gitLabWebhookService);
        twoPassOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/acme/infra", gh1.getWorkspace().getId().toString());
        twoPassOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://gitlab.com/acme/infra", gl.getWorkspace().getId().toString());
        twoPassOrder.verify(gitHubWebhookService).deleteWebhook(gh1.getWorkspace(), "gh-1");
        twoPassOrder.verify(gitHubWebhookService).deleteWebhook(gh2.getWorkspace(), "gh-2");
        twoPassOrder.verify(gitLabWebhookService).deleteWebhook(gl.getWorkspace(), "gl-1");

        verify(repoWebhookSyncScheduler, times(1)).scheduleSync(
                "https://github.com/acme/infra", gh1.getWorkspace().getId().toString());
        verify(transactions).clearRemoteHookId(gl.getId());
        verify(transactions).clearRemoteHookId(az.getId());
        verify(transactions).clearRemoteHookId(bb.getId());
    }

    @Test
    void migrateAllUnmigrated_keepsRemoteHookIdWhenV1DeleteFailsWithoutBlockingV2() {
        Webhook unconfirmedFalse = webhookFor(VcsType.GITHUB, "https://github.com/acme/repo-a", "gh-fail");
        Webhook forbiddenDelete = webhookFor(VcsType.GITLAB, "https://gitlab.com/acme/repo-b", "gl-denied");
        Webhook missingSource = webhookFor(VcsType.GITHUB, null, "no-src");
        Webhook blankSource = webhookFor(VcsType.GITHUB, "   ", "blank-src");

        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of(unconfirmedFalse, forbiddenDelete, missingSource, blankSource));
        when(transactions.markMigrated(unconfirmedFalse.getId())).thenReturn(true);
        when(transactions.markMigrated(forbiddenDelete.getId())).thenReturn(true);

        when(gitHubWebhookService.deleteWebhook(unconfirmedFalse.getWorkspace(), "gh-fail")).thenReturn(false);
        when(gitLabWebhookService.deleteWebhook(forbiddenDelete.getWorkspace(), "gl-denied"))
                .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY,
                        new byte[0], StandardCharsets.UTF_8));

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(2, 2, 0), summary);
        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/acme/repo-a", unconfirmedFalse.getWorkspace().getId().toString());
        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://gitlab.com/acme/repo-b", forbiddenDelete.getWorkspace().getId().toString());
        verify(transactions, never()).clearRemoteHookId(unconfirmedFalse.getId());
        verify(transactions, never()).clearRemoteHookId(forbiddenDelete.getId());
    }

    @Test
    void migrateAllUnmigrated_retriesPreviouslyMigratedRowsWithSyncErrorOrLeftoverRemoteHookId() {
        Webhook syncErrorRow = webhookFor(VcsType.GITHUB, "https://github.com/acme/retry-sync.git", null);
        syncErrorRow.setMigratedV2(true);
        syncErrorRow.setSyncError("The VCS provider could not be reached");

        Webhook leftoverHookRow = webhookFor(VcsType.BITBUCKET, "https://bitbucket.org/acme/retry-clean", "{bb-left}");
        leftoverHookRow.setMigratedV2(true);

        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of());
        when(transactions.findMigratedWebhooksNeedingRetry(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of(leftoverHookRow, syncErrorRow));
        when(bitBucketWebhookService.deleteWebhook(leftoverHookRow.getWorkspace(), "{bb-left}")).thenReturn(true);

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(0, 0, 0), summary);
        InOrder retryOrder = inOrder(repoWebhookSyncScheduler, bitBucketWebhookService, transactions);
        retryOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/acme/retry-sync", syncErrorRow.getWorkspace().getId().toString());
        retryOrder.verify(bitBucketWebhookService).deleteWebhook(leftoverHookRow.getWorkspace(), "{bb-left}");
        retryOrder.verify(transactions).clearRemoteHookId(leftoverHookRow.getId());
    }

    private Webhook webhookFor(VcsType vcsType, String source, String remoteHookId) {
        Vcs vcs = new Vcs();
        vcs.setVcsType(vcsType);

        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setSource(source);
        workspace.setVcs(vcs);

        Webhook webhook = new Webhook();
        webhook.setId(UUID.randomUUID());
        webhook.setWorkspace(workspace);
        webhook.setRemoteHookId(remoteHookId);
        webhook.setMigratedV2(false);
        return webhook;
    }
}
