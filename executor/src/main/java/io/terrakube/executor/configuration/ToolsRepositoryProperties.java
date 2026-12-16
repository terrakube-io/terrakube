package io.terrakube.executor.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the Terrakube tools/extensions Git repository cloned into job workspaces.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.tools")
public class ToolsRepositoryProperties {

    /** Git URL of the Terrakube extensions repository. */
    private String repository = "";

    /** Git branch of the Terrakube extensions repository. */
    private String branch = "";
}
