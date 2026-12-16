package io.terrakube.api.plugin.vcs;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for VCS webhooks.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.webhook")
public class WebhookProperties {

    /**
     * Whether to filter pull request webhooks and PR comments by target (base) branch.
     * When true, workspace qualification verifies that the PR's target (base) branch matches the workspace's configured branch.
     * Trigger branch patterns continue to match against the PR source (head) branch.
     * Defaults to false for backward compatibility.
     */
    private boolean prBaseBranchFilter = false;

    /**
     * Maximum allowed age or clock skew (in seconds) for Standard Webhooks {@code webhook-timestamp}
     * headers during signature verification. Defaults to 300 seconds (5 minutes).
     */
    private long timestampToleranceSeconds = 300;

    private V1 v1 = new V1();

    @Getter
    @Setter
    public static class V1 {
        /**
         * Whether legacy webhook v1 (/webhook/v1/{webhookId}) is disabled.
         * Defaults to true; when true, /webhook/v1/{webhookId} returns 404 Not Found and webhook creation/updates enforce v2.
         */
        private boolean disabled = true;

        /**
         * Whether the startup Quartz job that migrates remaining unmigrated v1 workspaces to v2 runs on API startup.
         * Only takes effect when {@link #disabled} is true.
         */
        private boolean migrationOnStartup = true;
    }
}
