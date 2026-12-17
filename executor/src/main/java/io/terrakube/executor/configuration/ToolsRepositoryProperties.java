package io.terrakube.executor.configuration;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for the Terrakube tools/extensions Git repository cloned into job workspaces.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "io.terrakube.tools")
public class ToolsRepositoryProperties {

    // Binding keeps a placeholder it cannot resolve, such as ${PatSecret} with no PatSecret set, as literal text.
    static final String RESOLVED = "(?s)(?!.*\\$\\{).*";
    static final String UNRESOLVED_MESSAGE = "must be set, the value is an unresolved placeholder";

    /** Git URL of the Terrakube extensions repository. Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String repository = "";

    /** Git branch of the Terrakube extensions repository. Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String branch = "";
}
