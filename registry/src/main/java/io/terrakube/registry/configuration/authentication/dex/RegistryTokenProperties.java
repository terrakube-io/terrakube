package io.terrakube.registry.configuration.authentication.dex;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for registry JWT validation under {@code io.terrakube.token.*}.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.token")
public class RegistryTokenProperties {

    /** Base64-encoded HMAC secret for Personal Access Tokens and Team Tokens. */
    private String pat = "";

    /** Base64-encoded HMAC secret for internal service and executor tokens. */
    private String internal = "";

    /** OIDC issuer URI (Dex). */
    private String issuerUri = "";

    /** Whether Dex tokens are validated against accepted audiences. */
    private boolean audienceValidation = false;

    /** Optional comma-separated additional accepted audiences for Dex tokens. */
    private String extraAudiences = "";
}
