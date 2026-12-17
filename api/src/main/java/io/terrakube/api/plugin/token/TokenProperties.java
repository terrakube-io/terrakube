package io.terrakube.api.plugin.token;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for authentication and token issuance under {@code io.terrakube.token.*}.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "io.terrakube.token")
public class TokenProperties {

    // Binding keeps a placeholder it cannot resolve, such as ${PatSecret} with no PatSecret set, as literal text.
    static final String RESOLVED = "(?s)(?!.*\\$\\{).*";
    static final String UNRESOLVED_MESSAGE = "must be set, the value is an unresolved placeholder";

    /** Base64-encoded HMAC secret for Personal Access Tokens and Team Tokens. Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String pat = "";

    /** Base64-encoded HMAC secret for internal service and executor tokens. Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String internal = "";

    /** OIDC issuer URI (Dex). Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String issuerUri = "";

    /** OIDC client ID accepted for Dex tokens. Required. */
    @NotBlank
    @Pattern(regexp = RESOLVED, message = UNRESOLVED_MESSAGE)
    private String clientId = "";

    /** Whether Dex tokens are validated against {@link #clientId} and {@link #extraAudiences}. */
    private boolean audienceValidation = false;

    /** Optional comma-separated additional accepted audiences for Dex tokens. */
    private String extraAudiences = "";

    /** Maximum lifetime in days for newly issued PATs and team tokens (0 means unlimited). */
    private int maxDays = 0;

    /** Whether an expiring PAT may mint other PATs and team tokens within its own lifetime. */
    private boolean allowPatIssuance = false;
}
