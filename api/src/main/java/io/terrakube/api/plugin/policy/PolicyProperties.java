package io.terrakube.api.plugin.policy;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for OPA policy drift evaluation and evaluation record retention.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.policy")
public class PolicyProperties {

    private Drift drift = new Drift();
    private Evaluation evaluation = new Evaluation();

    @Getter
    @Setter
    public static class Drift {
        /** Quartz cron expression for scheduled policy drift evaluation scans. */
        private String cron = "0 0 2 * * ?";

        /** Maximum workspaces scanned per batch during drift evaluation. */
        private int batchSize = 50;

        /** Maximum drift evaluation jobs scheduled in a single sweep. */
        private int maxJobsPerRun = 100;

        /** Maximum concurrently active policy drift jobs. */
        private int maxActiveJobs = 5;

        /** Delay in minutes before scheduling a follow-up sweep when capped. */
        private int followUpDelayMinutes = 2;

        /** Cooldown in hours between policy drift evaluations for a workspace. */
        private int cooldownHours = 12;
    }

    @Getter
    @Setter
    public static class Evaluation {
        /** Quartz cron expression for pruning old policy evaluation records. */
        private String retentionCron = "0 0 4 * * ?";

        /** Retention period in days for policy evaluation records and overrides. */
        private long retentionDays = 90;
    }
}
