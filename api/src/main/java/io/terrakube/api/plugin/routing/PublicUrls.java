package io.terrakube.api.plugin.routing;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Public addresses of the API for split-domain and single-domain deployments.
 *
 * <p>Single-domain mode is on exactly when {@code io.terrakube.public-url} is set. An explicitly
 * set {@code io.terrakube.hostname} still wins for generated API URLs, so existing installations
 * and dedicated API hostnames keep their URLs. That is the migration path: with both set, discovery
 * advertises the {@code /api} paths while state, upload, log and webhook URLs stay on the old API
 * host until TerrakubeHostname is removed.
 *
 * <p>{@code io.terrakube.webhook.public-url} moves only VCS webhook URLs to another base, for
 * deployments that keep the API private and expose {@code /webhook/v2/*} through a public relay.
 * Unlike the public URL it may carry a path, such as an API Gateway stage or a reverse-proxy subpath.
 * {@code io.terrakube.vcs.public-url} optionally overrides the OAuth callback base. When it is
 * unset, callbacks use the API base URL independently of the webhook setting.
 */
@Slf4j
@Component
public class PublicUrls {

    private final String publicUrl;
    private final String hostname;
    private final String webhookPublicUrl;
    private final String vcsPublicUrl;

    public PublicUrls(@Value("${io.terrakube.public-url:}") String publicUrl,
                      @Value("${io.terrakube.hostname:}") String hostname,
                      @Value("${io.terrakube.webhook.public-url:}") String webhookPublicUrl,
                      @Value("${io.terrakube.vcs.public-url:}") String vcsPublicUrl) {
        this.publicUrl = validateBaseUrl("TerrakubePublicUrl", publicUrl);
        this.hostname = hostname == null ? "" : hostname.trim();
        this.webhookPublicUrl = validatePublicUrlWithOptionalPath("TerrakubeWebhookPublicUrl", webhookPublicUrl);
        this.vcsPublicUrl = validatePublicUrlWithOptionalPath("TerrakubeVcsPublicUrl", vcsPublicUrl);
        if (this.publicUrl.isEmpty() && this.hostname.isEmpty()) {
            throw new IllegalStateException(
                    "Set TerrakubeHostname (split-domain) or TerrakubePublicUrl (single-domain)");
        }
        if (!this.publicUrl.isEmpty() && !this.hostname.isEmpty()) {
            String webhookTarget = this.webhookPublicUrl.isEmpty() ? "https://" + this.hostname : this.webhookPublicUrl;
            log.warn("Both TerrakubePublicUrl ({}) and TerrakubeHostname ({}) are set: discovery uses {}/api paths, "
                    + "but generated state, upload and log URLs still point at https://{}. "
                    + "Webhook URLs point at {}. Unset TerrakubeHostname once clients have moved to the shared host.",
                    this.publicUrl, this.hostname, this.publicUrl, this.hostname, webhookTarget);
        }
    }

    public boolean isSingleDomain() {
        return !publicUrl.isEmpty();
    }

    /** The configured public URL, or an empty string in split-domain mode. */
    public String publicUrl() {
        return publicUrl;
    }

    /** Host (and port, if any) of the public URL, or an empty string in split-domain mode. */
    public String publicHost() {
        return publicUrl.isEmpty() ? "" : URI.create(publicUrl).getRawAuthority();
    }

    /**
     * Base for absolute API URLs handed to clients. Append a legacy path such as
     * {@code /tfstate/v1/...}; in single-domain mode the canonical {@code /api} prefix is included.
     */
    public String apiBaseUrl() {
        if (!hostname.isEmpty()) {
            return "https://" + hostname;
        }
        return publicUrl + "/api";
    }

    /**
     * Base for VCS webhook URLs registered with providers. Append {@code /webhook/v2/{id}}. Uses
     * {@code io.terrakube.webhook.public-url} when set, otherwise the same base as {@link #apiBaseUrl()}.
     */
    public String webhookBaseUrl() {
        return webhookPublicUrl.isEmpty() ? apiBaseUrl() : webhookPublicUrl;
    }

    /**
     * OAuth callback URL for VCS connections. An explicit URL may include a path prefix.
     * Defaults to the API base URL.
     */
    public String oauthBaseUrl() {
        return vcsPublicUrl.isEmpty() ? apiBaseUrl() : vcsPublicUrl;
    }

    private static String validatePublicUrlWithOptionalPath(String setting, String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String url = value.trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        URI uri = parseAbsoluteHttpUrl(setting, url);
        String rawPath = uri.getRawPath();
        if ((rawPath != null && rawPath.endsWith("/")) || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw invalid(setting, url,
                    "an absolute http(s) URL with no query, fragment or user info and no trailing slash");
        }
        return url;
    }

    /**
     * Default host for the dynamic-credential token issuer when DynamicCredentialHostname is unset:
     * an explicitly set hostname first (so migrating installations keep their issuer), then the
     * public URL's host.
     */
    public String issuerHost() {
        return hostname.isEmpty() ? publicHost() : hostname;
    }

    /** Prefix for relative API paths handed to clients: {@code /api} in single-domain mode. */
    public String apiPathPrefix() {
        return isSingleDomain() ? "/api" : "";
    }

    static String validateBaseUrl(String setting, String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String url = value.trim();
        URI uri = parseAbsoluteHttpUrl(setting, url);
        boolean noPath = uri.getRawPath() == null || uri.getRawPath().isEmpty();
        if (!noPath || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw invalid(setting, url, "an absolute http(s) URL with no path, query or trailing slash");
        }
        return url;
    }

    private static URI parseAbsoluteHttpUrl(String setting, String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw invalid(setting, url, "an absolute http(s) URL");
        }
        boolean httpScheme = "https".equals(uri.getScheme()) || "http".equals(uri.getScheme());
        if (!httpScheme || uri.getHost() == null) {
            throw invalid(setting, url, "an absolute http(s) URL");
        }
        return uri;
    }

    private static IllegalStateException invalid(String setting, String url, String requirement) {
        return new IllegalStateException(setting + " must be " + requirement
                + ", e.g. https://terrakube.example.com (got: " + url + ")");
    }
}
