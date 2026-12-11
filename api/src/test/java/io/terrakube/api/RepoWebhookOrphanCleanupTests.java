package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookOrphanSweepJob;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.repository.RepoWebhookRepository;
import io.terrakube.api.repository.WebhookRepository;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.webhook.RepoWebhook;
import io.terrakube.api.rs.webhook.Webhook;

/**
 * A repo_webhook row that nothing uses any more keeps its VCS connection from being deleted (issue 4108).
 * Deleting the last workspace that uses a repository's shared (v2) webhook has to reconcile that webhook,
 * and the sweep catches the rows left behind anyway.
 */
class RepoWebhookOrphanCleanupTests extends ServerApplicationTests {

    private static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String SYNC_GROUP = "repo-webhook-sync";

    @Autowired
    private WebhookRepository webhookRepository;

    @Autowired
    private RepoWebhookRepository repoWebhookRepository;

    @Autowired
    private RepoWebhookOrphanSweepJob orphanSweepJob;

    private final List<RepoWebhook> repoWebhooks = new ArrayList<>();
    private final List<Workspace> workspaces = new ArrayList<>();

    @BeforeEach
    void holdScheduledJobs() throws SchedulerException {
        // Keeps the requested sync job in the store, so the test can see it.
        pauseScheduler();
    }

    @AfterEach
    void cleanup() throws SchedulerException {
        try {
            for (JobKey key : syncJobs()) {
                scheduler.deleteJob(key);
            }
            repoWebhookRepository.deleteAll(repoWebhooks);
            repoWebhooks.clear();
            // Other tests look for workspaces with a migrated webhook; the webhooks stay with them, hidden.
            workspaces.forEach(workspace -> workspaceRepository.markDeleted(workspace.getId()));
            workspaces.clear();
        } finally {
            resumeScheduler();
        }
    }

    @Test
    void deletingAWorkspaceWithASharedWebhookSchedulesItsRepositorySync() throws SchedulerException {
        String repository = "https://github.com/acme/delete-sync-" + UUID.randomUUID();
        Workspace workspace = workspaceWithWebhook(repository + ".git", true);

        assertThat(webhookRepository.countMigratedV2ByWorkspaceId(workspace.getId())).isEqualTo(1);
        deleteThroughTheApi(workspace);

        assertThat(syncRequestedFor(repository)).isTrue();
        assertThat(webhookRepository.countMigratedV2ByWorkspaceId(workspace.getId()))
                .as("the webhook of a deleted workspace still counts, or no sync would be requested")
                .isEqualTo(1);
    }

    @Test
    void deletingAWorkspaceWithALegacyWebhookSchedulesNoSync() throws SchedulerException {
        String repository = "https://github.com/acme/delete-legacy-" + UUID.randomUUID();
        Workspace workspace = workspaceWithWebhook(repository + ".git", false);

        deleteThroughTheApi(workspace);

        assertThat(syncRequestedFor(repository)).isFalse();
    }

    @Test
    void theSweepSyncsARepoWebhookThatNoWorkspaceUses() throws Exception {
        String orphan = "https://github.com/acme/orphan-" + UUID.randomUUID();
        String used = "https://github.com/acme/used-" + UUID.randomUUID();
        repoWebhook(orphan);
        repoWebhook(used);
        workspaceWithWebhook(used + ".git", true);

        orphanSweepJob.execute(null);

        assertThat(syncRequestedFor(orphan)).isTrue();
        assertThat(syncRequestedFor(used)).isFalse();
    }

    private void repoWebhook(String repositoryUrl) {
        RepoWebhook repoWebhook = new RepoWebhook();
        repoWebhook.setRepositoryUrl(repositoryUrl);
        repoWebhook.setWebhookSecret(UUID.randomUUID().toString());
        repoWebhooks.add(repoWebhookRepository.saveAndFlush(repoWebhook));
    }

    private Workspace workspaceWithWebhook(String source, boolean migratedV2) {
        Workspace workspace = new Workspace();
        workspace.setName("delete-sync-" + UUID.randomUUID());
        workspace.setSource(source);
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.2.5");
        workspace.setOrganization(organizationRepository.getReferenceById(UUID.fromString(ORG_ID)));
        workspace = workspaceRepository.saveAndFlush(workspace);
        workspaces.add(workspace);

        Webhook webhook = new Webhook();
        webhook.setId(UUID.randomUUID());
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(migratedV2);
        webhookRepository.saveAndFlush(webhook);
        return workspace;
    }

    private void deleteThroughTheApi(Workspace workspace) {
        // The same request the UI sends to delete a workspace.
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),
                        "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"workspace\",\"id\":\"" + workspace.getId() + "\","
                        + "\"attributes\":{\"name\":\"" + workspace.getName().substring(0, 21) + "_DEL_test\","
                        + "\"deleted\":\"true\"}}}")
                .when()
                .patch("/api/v1/organization/" + ORG_ID + "/workspace/" + workspace.getId())
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    private boolean syncRequestedFor(String repository) throws SchedulerException {
        for (JobKey key : syncJobs()) {
            String url = scheduler.getJobDetail(key).getJobDataMap()
                    .getString(RepoWebhookSyncScheduler.DATA_KEY_REPOSITORY_URL);
            if (Objects.equals(url, repository)) {
                return true;
            }
        }
        return false;
    }

    private List<JobKey> syncJobs() throws SchedulerException {
        return new ArrayList<>(scheduler.getJobKeys(GroupMatcher.jobGroupEquals(SYNC_GROUP)));
    }
}
