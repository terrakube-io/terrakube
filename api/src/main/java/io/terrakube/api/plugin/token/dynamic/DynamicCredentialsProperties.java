package io.terrakube.api.plugin.token.dynamic;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for OIDC dynamic credentials signing, JWT claims, and Vault login.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.dynamic.credentials")
public class DynamicCredentialsProperties {

    /** Optional hostname override for the dynamic-credential JWT issuer. */
    private String hostname = "";

    /** Key ID ({@code kid}) published in JWKS and placed in issued dynamic-credential JWT headers. */
    private String kid = "03446895-220d-47e1-9564-4eeaa3691b42";

    /** Lifetime of issued dynamic-credential JWTs in minutes. */
    private int ttl = 30;

    /** JWS algorithm of issued dynamic-credential JWTs: {@code RS256} or {@code RS512}. */
    private String algorithm = "RS512";

    /** Signing backend: {@code pem} or {@code aws-kms}. */
    private String signingProvider = "pem";

    /** Path to the PEM-encoded RSA public key when {@link #signingProvider} is {@code pem}. */
    private String publicKeyPath = "";

    /** Path to the PEM-encoded RSA private key when {@link #signingProvider} is {@code pem}. */
    private String privateKeyPath = "";

    /** AWS KMS key ARN when {@link #signingProvider} is {@code aws-kms}. */
    private String kmsKeyArn = "";

    private Vault vault = new Vault();
    private Toggle runPhase = new Toggle(true);
    private Toggle projectInSubject = new Toggle(false);
    private Toggle projectOnlySubject = new Toggle(false);

    @Getter
    @Setter
    public static class Vault {
        /** TCP connect timeout for Vault JWT login requests, in seconds. */
        private int connectTimeoutSeconds = 3;

        /** Socket read timeout for Vault JWT login requests, in seconds. */
        private int readTimeoutSeconds = 10;

        /** Overall deadline across Vault JWT login retries, in seconds. */
        private int deadlineSeconds = 20;

        /**
         * Deadline shared by all the Vault logins of a step (the default configuration and the tagged ones), in
         * seconds. Never shorter than {@link #deadlineSeconds}.
         */
        private int totalDeadlineSeconds = 40;
    }

    @Getter
    @Setter
    public static class Toggle {
        private boolean enabled;

        public Toggle() {
        }

        public Toggle(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
