package io.terrakube.api.plugin.notification;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for outbound notification dispatch, outbox polling, retention, and SSRF checks.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.notification")
public class NotificationProperties {

    /**
     * Grace window in seconds before the outbox poller may deliver notifications for recoverable
     * statuses (such as a transient dispatch failure).
     */
    private long recoverableStatusGraceSeconds = 90;

    private Dispatch dispatch = new Dispatch();
    private Poller poller = new Poller();
    private Outbox outbox = new Outbox();
    private Ssrf ssrf = new Ssrf();

    @Getter
    @Setter
    public static class Dispatch {
        private Executor executor = new Executor();

        @Getter
        @Setter
        public static class Executor {
            /** Core threads for immediate notification delivery. */
            private int corePoolSize = 10;

            /** Maximum threads for immediate notification delivery. */
            private int maxPoolSize = 20;

            /** Bounded queue capacity for immediate notification delivery. */
            private int queueCapacity = 200;
        }
    }

    @Getter
    @Setter
    public static class Poller {
        /** Maximum pending outbox rows dispatched per poller tick. */
        private int batchSize = 200;

        /** Minutes after which a row stuck in SENDING is reclaimed by the poller. */
        private long stuckSendingThresholdMinutes = 5;
    }

    @Getter
    @Setter
    public static class Outbox {
        /** Retention period in days for terminal notification outbox rows. */
        private long retentionDays = 90;
    }

    @Getter
    @Setter
    public static class Ssrf {
        /** Whether private, loopback, and link-local notification destinations are blocked. */
        private boolean blockPrivateNetworks = true;
    }
}
