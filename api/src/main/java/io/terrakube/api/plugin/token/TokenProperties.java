package io.terrakube.api.plugin.token;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for authentication and token issuance under {@code io.terrakube.token.*}.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.token")
public class TokenProperties {

    /** Base64-encoded HMAC secret for Personal Access Tokens and Team Tokens. */
    private String pat = "";

    /** Base64-encoded HMAC secret for internal service and executor tokens. */
    private String internal = "";

    /** OIDC issuer URI (Dex). */
    private String issuerUri = "";

    /** OIDC client ID accepted for Dex tokens. */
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
