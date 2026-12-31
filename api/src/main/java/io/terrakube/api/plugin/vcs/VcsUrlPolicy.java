package io.terrakube.api.plugin.vcs;

import io.terrakube.api.rs.vcs.Vcs;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;

/** The same rules apply when saving a connection and when using one saved by an older API. */
@Component
public class VcsUrlPolicy {
    private final String uiUrl;
    private final boolean allowHttpLoopback;

    public VcsUrlPolicy(@Value("${io.terrakube.ui.url:}") String uiUrl,
            @Value("${io.terrakube.vcs.allow-http-loopback:false}") boolean allowHttpLoopback,
            Environment environment) {
        this.uiUrl = uiUrl;
        this.allowHttpLoopback = allowHttpLoopback && environment.matchesProfiles("dev", "development", "test");
    }

    public Optional<String> validationError(Vcs vcs) {
        if (!VcsApiUrlValidator.isValidHttpBaseUrl(vcs.getEndpoint(), allowHttpLoopback)
                || !VcsApiUrlValidator.isValidHttpBaseUrl(vcs.getApiUrl(), allowHttpLoopback)) {
            return Optional.of("Use HTTPS VCS base URLs without credentials, query or fragment.");
        }
        if (!isValidRedirect(vcs.getRedirectUrl())) {
            return Optional.of("The VCS redirect URL must be blank or use the configured Terrakube UI origin.");
        }
        return Optional.empty();
    }

    public boolean isValidRedirect(String redirectUrl) {
        if (redirectUrl == null || redirectUrl.isBlank()) {
            return true;
        }
        if (uiUrl == null || uiUrl.isBlank()) {
            return false;
        }
        try {
            URI redirect = new URI(redirectUrl);
            int port = VcsApiUrlValidator.effectivePort(redirect);
            return port > 0 && port <= 65535 && VcsApiUrlValidator.isSameOrigin(new URI(uiUrl), redirect);
        } catch (URISyntaxException _) {
            return false;
        }
    }
}
