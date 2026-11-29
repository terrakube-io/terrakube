package io.terrakube.api.plugin.scheduler.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
    void migrateAllUnmigrated_migratesAllSupportedProvidersSequentially() {
        Webhook gh = webhookFor(VcsType.GITHUB, "https://github.com/acme/infra.git", "gh-1");
        Webhook gl = webhookFor(VcsType.GITLAB, "https://gitlab.com/acme/infra.git", "gl-1");
        Webhook az = webhookFor(VcsType.AZURE_DEVOPS, "https://dev.azure.com/org/proj/_git/repo", "az-1");
        Webhook bb = webhookFor(VcsType.BITBUCKET, "https://bitbucket.org/acme/infra.git", "{bb-1}");

        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of(gh, gl, az, bb));
        when(transactions.markMigrated(any())).thenReturn(true);

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(4, 0, 0), summary);

        InOrder inOrder = inOrder(gitHubWebhookService, gitLabWebhookService, azDevOpsWebhookService,
                bitBucketWebhookService, transactions, repoWebhookSyncScheduler);
        inOrder.verify(gitHubWebhookService).deleteWebhook(gh.getWorkspace(), "gh-1");
        inOrder.verify(transactions).markMigrated(gh.getId());
        inOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/acme/infra", gh.getWorkspace().getId().toString());

        inOrder.verify(gitLabWebhookService).deleteWebhook(gl.getWorkspace(), "gl-1");
        inOrder.verify(transactions).markMigrated(gl.getId());
        inOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://gitlab.com/acme/infra", gl.getWorkspace().getId().toString());

        inOrder.verify(azDevOpsWebhookService).deleteWebhook(az.getWorkspace(), "az-1");
        inOrder.verify(transactions).markMigrated(az.getId());
        inOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://dev.azure.com/org/proj/repo", az.getWorkspace().getId().toString());

        inOrder.verify(bitBucketWebhookService).deleteWebhook(bb.getWorkspace(), "{bb-1}");
        inOrder.verify(transactions).markMigrated(bb.getId());
        inOrder.verify(repoWebhookSyncScheduler).scheduleSync(
                "https://bitbucket.org/acme/infra", bb.getWorkspace().getId().toString());
    }

    @Test
    void migrateAllUnmigrated_tolerates404OnLegacyV1DeleteAndIsolatesFailures() {
        Webhook missingRemoteHook = webhookFor(VcsType.GITHUB, "https://github.com/acme/repo-a", "gone-id");
        Webhook forbiddenHook = webhookFor(VcsType.GITLAB, "https://gitlab.com/acme/repo-b", "gl-denied");
        Webhook healthyBitbucket = webhookFor(VcsType.BITBUCKET, "https://bitbucket.org/acme/repo-c", "{bb-ok}");
        Webhook missingSource = webhookFor(VcsType.GITHUB, null, "no-src");

        when(transactions.findUnmigratedV1Webhooks(WebhookV1ToV2MigrationService.SUPPORTED_VCS_TYPES))
                .thenReturn(List.of(missingRemoteHook, forbiddenHook, healthyBitbucket, missingSource));

        doThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY,
                new byte[0], StandardCharsets.UTF_8))
                .when(gitHubWebhookService).deleteWebhook(missingRemoteHook.getWorkspace(), "gone-id");

        doThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY,
                new byte[0], StandardCharsets.UTF_8))
                .when(gitLabWebhookService).deleteWebhook(forbiddenHook.getWorkspace(), "gl-denied");

        when(transactions.markMigrated(missingRemoteHook.getId())).thenReturn(true);
        when(transactions.markMigrated(healthyBitbucket.getId())).thenReturn(true);

        WebhookV1ToV2MigrationService.MigrationSummary summary = service.migrateAllUnmigrated();

        assertEquals(new WebhookV1ToV2MigrationService.MigrationSummary(2, 1, 1), summary);
        verify(transactions).markMigrated(missingRemoteHook.getId());
        verify(transactions, never()).markMigrated(forbiddenHook.getId());
        verify(transactions).recordMigrationError(eq(forbiddenHook.getId()), anyString());
        verify(transactions).markMigrated(healthyBitbucket.getId());
        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://github.com/acme/repo-a", missingRemoteHook.getWorkspace().getId().toString());
        verify(repoWebhookSyncScheduler).scheduleSync(
                "https://bitbucket.org/acme/repo-c", healthyBitbucket.getWorkspace().getId().toString());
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
