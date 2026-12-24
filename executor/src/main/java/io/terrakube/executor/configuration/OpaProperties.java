package io.terrakube.executor.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for in-runner OPA policy evaluation.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.opa")
public class OpaProperties {

    /** Default OPA binary version when a policy set does not specify one. */
    private String defaultVersion = "1.20.2";

    private Concurrency concurrency = new Concurrency();

    @Getter
    @Setter
    public static class Concurrency {
        /** Core thread pool size for parallel OPA policy evaluations. */
        private int core = 8;

        /** Maximum thread pool size for parallel OPA policy evaluations. */
        private int max = 16;
    }
}
