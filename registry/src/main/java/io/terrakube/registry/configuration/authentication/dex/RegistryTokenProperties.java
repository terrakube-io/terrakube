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

    /** Base64-encoded HMAC secret for Personal Access Tokens and Team Tokens. Required with DEX authentication. */
    private String pat = "";

    /** Base64-encoded HMAC secret for internal service and executor tokens. Required with DEX authentication. */
    private String internal = "";

    /** OIDC issuer URI (Dex). */
    private String issuerUri = "";

    /** Whether Dex tokens are validated against accepted audiences. */
    private boolean audienceValidation = false;

    /** Optional comma-separated additional accepted audiences for Dex tokens. */
    private String extraAudiences = "";

    /**
     * Fails when a secret that DEX authentication needs is missing. Called by {@link DexWebSecurityAdapter} only, as the
     * other authentication types never read them. Binding keeps a placeholder it cannot resolve, such as
     * {@code ${PatSecret}} with no {@code PatSecret} set, as literal text, so that counts as missing too.
     */
    void requireSecrets() {
        requireSetting("io.terrakube.token.pat (PatSecret)", pat);
        requireSetting("io.terrakube.token.internal (InternalSecret)", internal);
    }

    private static void requireSetting(String name, String value) {
        if (value == null || value.isBlank() || value.contains("${")) {
            throw new IllegalStateException(name + " must be set for DEX authentication");
        }
    }
}
