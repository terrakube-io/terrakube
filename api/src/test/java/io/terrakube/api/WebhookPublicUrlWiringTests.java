package io.terrakube.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.state.RemoteTfeService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabWebhookService;

/**
 * Only webhook callbacks move to io.terrakube.webhook.public-url. OAuth callbacks, state and log
 * URLs keep the API base.
 */
@TestPropertySource(properties = {
    "io.terrakube.webhook.public-url=https://hooks.example.com/relay",
    "spring.quartz.auto-startup=false"
})
class WebhookPublicUrlWiringTests extends ServerApplicationTests {

    private static final String WEBHOOK_BASE = "https://hooks.example.com/relay";

    @Autowired
    PublicUrls publicUrls;

    @Autowired
    GitHubWebhookService gitHubWebhookService;

    @Autowired
    GitLabWebhookService gitLabWebhookService;

    @Autowired
    AzDevOpsWebhookService azDevOpsWebhookService;

    @Autowired
    BitBucketWebhookService bitBucketWebhookService;

    @Autowired
    GitLabTokenService gitLabTokenService;

    @Autowired
    AzDevOpsTokenService azDevOpsTokenService;

    @Autowired
    RemoteTfeService remoteTfeService;

    @Test
    void everyWebhookServiceUsesTheWebhookPublicUrl() {
        assertEquals(WEBHOOK_BASE, publicUrls.webhookBaseUrl());
        assertEquals(WEBHOOK_BASE, ReflectionTestUtils.getField(gitHubWebhookService, "webhookBaseUrl"));
        assertEquals(WEBHOOK_BASE, ReflectionTestUtils.getField(gitLabWebhookService, "webhookBaseUrl"));
        assertEquals(WEBHOOK_BASE, ReflectionTestUtils.getField(azDevOpsWebhookService, "webhookBaseUrl"));
        assertEquals(WEBHOOK_BASE, ReflectionTestUtils.getField(bitBucketWebhookService, "webhookBaseUrl"));
    }

    @Test
    void oauthCallbacksAndStateKeepTheApiBase() {
        String apiBase = publicUrls.apiBaseUrl();
        assertNotEquals(WEBHOOK_BASE, apiBase);
        assertEquals(apiBase, ReflectionTestUtils.getField(gitLabTokenService, "oauthBaseUrl"));
        assertEquals(apiBase, ReflectionTestUtils.getField(azDevOpsTokenService, "oauthBaseUrl"));
        assertEquals(apiBase, ReflectionTestUtils.getField(remoteTfeService, "apiBaseUrl"));
    }
}
