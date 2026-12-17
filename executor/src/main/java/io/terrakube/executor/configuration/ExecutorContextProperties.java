package io.terrakube.executor.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for executor HTTP calls to the API job context endpoint.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.context")
public class ExecutorContextProperties {

    /** TCP connect timeout in milliseconds for job context API calls. */
    private int connectTimeoutMs = 5000;

    /** Socket read timeout in milliseconds for job context API calls. */
    private int readTimeoutMs = 15000;
}
