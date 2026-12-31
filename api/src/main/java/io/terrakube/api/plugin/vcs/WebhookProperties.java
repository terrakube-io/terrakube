package io.terrakube.api.plugin.vcs;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for VCS webhooks.
 */
@Slf4j
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "io.terrakube.webhook")
public class WebhookProperties {

    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 1024 * 1024;
    public static final int HARD_MAX_PAYLOAD_BYTES = 5 * 1024 * 1024;

    /**
     * Maximum raw request-body size accepted by the public v1 and v2 webhook endpoints.
     * The upper validation bound keeps the limit mandatory and prevents configuration from
     * restoring an effectively unbounded pre-authentication allocation.
     */
    @Min(1)
    @Max(HARD_MAX_PAYLOAD_BYTES)
    private int maxPayloadBytes = DEFAULT_MAX_PAYLOAD_BYTES;

    /**
     * Whether to filter pull request webhooks and PR comments by target (base) branch.
     * When true, workspace qualification verifies that the PR's target (base) branch matches the workspace's configured branch.
     * Trigger branch patterns continue to match against the PR source (head) branch.
     * Defaults to false for backward compatibility.
     */
    private boolean prBaseBranchFilter = false;

    /**
     * Optional public base URL registered with VCS providers for inbound webhook callbacks.
     */
    private String publicUrl = "";

    /**
     * GitHub webhook insecure_ssl flag. Defaults to "0" so GitHub verifies the TLS
     * certificate of the webhook endpoint; set to "1" only for deployments serving
     * a self-signed certificate that GitHub cannot verify.
     */
    @Pattern(regexp = "0|1", message = "must be 0 or 1")
    private String insecureSsl = "0";

    @PostConstruct
    public void checkSettings() {
        if ("1".equals(insecureSsl)) {
            log.warn("io.terrakube.webhook.insecure-ssl=1: GitHub will not verify the TLS certificate of the "
                    + "webhook endpoint. Only use this for deployments serving a self-signed certificate; "
                    + "set it to 0 (the default) otherwise.");
        }
    }

    private V1 v1 = new V1();
    private Dispatch dispatch = new Dispatch();
    private WorkspaceFanout workspaceFanout = new WorkspaceFanout();
    private Poller poller = new Poller();
    private Delivery delivery = new Delivery();
    private OrphanSweep orphanSweep = new OrphanSweep();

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

    @Getter
    @Setter
    public static class Dispatch {
        private Executor executor = new Executor();
        private Http http = new Http();

        @Getter
        @Setter
        public static class Executor {
            /** Core threads for immediate shared-webhook dispatch. */
            private int corePoolSize = 10;

            /** Maximum threads for immediate shared-webhook dispatch. */
            private int maxPoolSize = 20;

            /** Bounded queue capacity for immediate shared-webhook dispatch. */
            private int queueCapacity = 200;
        }

        @Getter
        @Setter
        public static class Http {
            /** TCP connect timeout in seconds for VCS webhook API calls. */
            private long connectTimeoutSeconds = 5;

            /** Socket response timeout in seconds for VCS webhook API calls. */
            private long responseTimeoutSeconds = 30;

            /** Pool lease wait timeout in seconds for VCS webhook API calls. */
            private long connectionRequestTimeoutSeconds = 2;
        }
    }

    @Getter
    @Setter
    public static class WorkspaceFanout {
        /** Maximum workspaces processed concurrently for a single shared webhook delivery. */
        private int concurrency = 4;

        /** Bounded queue capacity for workspace fan-out tasks. */
        private int queueCapacity = 200;
    }

    @Getter
    @Setter
    public static class Poller {
        /** Maximum pending webhook deliveries dispatched per poller tick. */
        private int batchSize = 200;

        /** Minutes after which a delivery stuck in PROCESSING is reclaimed by the poller. */
        private long stuckProcessingThresholdMinutes = 5;
    }

    @Getter
    @Setter
    public static class Delivery {
        /** Retention period in days for sensitive data on terminal shared-webhook delivery rows. */
        private long retentionDays = 30;
    }

    @Getter
    @Setter
    public static class OrphanSweep {
        /** Quartz cron expression for sweeping unused shared repository webhooks. */
        private String cron = "0 20 * * * ?";
    }
}
