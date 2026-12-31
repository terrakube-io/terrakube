package io.terrakube.common.vcs;

import java.net.IDN;
import java.util.Objects;
import org.eclipse.jgit.errors.UnsupportedCredentialItem;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;

/** Only answer HTTP authentication challenges for the configured Git origin, including recursive clones. */
public final class OriginScopedCredentialsProvider extends CredentialsProvider {
    private final CredentialsProvider delegate;
    private final URIish allowedOrigin;

    public OriginScopedCredentialsProvider(CredentialsProvider delegate, URIish allowedOrigin) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.allowedOrigin = Objects.requireNonNull(allowedOrigin, "allowedOrigin");
    }

    @Override
    public boolean isInteractive() {
        return delegate.isInteractive();
    }

    @Override
    public boolean supports(CredentialItem... items) {
        return delegate.supports(items);
    }

    @Override
    public boolean get(URIish uri, CredentialItem... items) throws UnsupportedCredentialItem {
        return sameOrigin(allowedOrigin, uri) && delegate.get(uri, items);
    }

    private static boolean sameOrigin(URIish allowed, URIish requested) {
        if (requested == null) {
            return false;
        }
        String allowedScheme = normalizeScheme(allowed.getScheme());
        String requestedScheme = normalizeScheme(requested.getScheme());
        if (!("http".equals(allowedScheme) || "https".equals(allowedScheme))
                || !Objects.equals(allowedScheme, requestedScheme)) {
            return false;
        }
        return sameHost(allowed.getHost(), requested.getHost())
                && effectivePort(allowed, allowedScheme) == effectivePort(requested, requestedScheme);
    }

    /** Compare Git host names only. Each transport also checks its scheme and effective port. */
    public static boolean sameHost(String allowed, String requested) {
        String normalized = normalizeHost(allowed);
        return normalized != null && normalized.equals(normalizeHost(requested));
    }

    private static String normalizeScheme(String scheme) {
        return scheme == null ? null : scheme.toLowerCase(java.util.Locale.ROOT);
    }

    private static String normalizeHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String normalized = host;
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isBlank()) {
            return null;
        }
        try {
            if (!normalized.contains(":")) {
                normalized = IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES);
            }
            return normalized.toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int effectivePort(URIish uri, String scheme) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equals(scheme) ? 443 : 80;
    }
}
