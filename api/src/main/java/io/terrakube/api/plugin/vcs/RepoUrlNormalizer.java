package io.terrakube.api.plugin.vcs;

import java.net.URI;
import java.util.Locale;

public final class RepoUrlNormalizer {

    private RepoUrlNormalizer() {
    }

    public static String normalize(String url) {
        if (url == null) {
            return null;
        }
        String normalized = url.trim();

        // Strip userinfo component (e.g. "org@" in https://org@dev.azure.com/...)
        // and remove the Azure DevOps "_git" path segment so that
        // "https://org@dev.azure.com/org/proj/_git/repo" and
        // "https://dev.azure.com/org/proj/repo" coalesce to the same key.
        try {
            URI uri = new URI(normalized);
            if (uri.getUserInfo() != null) {
                // Rebuild without userinfo
                normalized = new URI(uri.getScheme(), null, uri.getHost(),
                        uri.getPort(), uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
            }
        } catch (Exception e) {
            // Not a valid URI — continue with the raw string
        }

        // Remove /_git/ path segment (Azure DevOps specific)
        normalized = normalized.replaceFirst("/_git/", "/");

        // A stored URL and a delivery can be processed on different replicas.
        normalized = normalized.toLowerCase(Locale.ROOT);
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.endsWith(".git")) {
            normalized = normalized.substring(0, normalized.length() - 4);
        }
        return normalized;
    }

    /**
     * Case-insensitive lookup of an already normalized webhook URL. Match String.equalsIgnoreCase,
     * including URLs stored under a different default locale. Normalizing again would strip a second
     * suffix from repositories named e.g. "project.git" whose clone URL ends in ".git.git".
     */
    public static String lookupKey(String normalizedUrl) {
        if (normalizedUrl == null) {
            return null;
        }
        return normalizedUrl.codePoints()
                .map(Character::toUpperCase)
                .map(Character::toLowerCase)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }
}

