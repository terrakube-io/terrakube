package io.terrakube.common.vcs;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Validates that a git repository URL targets an allowed host, scheme, and port
 * for its attached VCS connection so credentials are never sent to untrusted or plaintext endpoints.
 */
public final class VcsGitSourceValidator {

    private VcsGitSourceValidator() {
    }

    public static boolean isAllowedGitSource(String vcsType, String endpoint, String apiUrl, String repositoryUrl) {
        if (vcsType == null || vcsType.isBlank() || repositoryUrl == null || repositoryUrl.isBlank()) {
            return false;
        }
        String trimmed = repositoryUrl.trim();
        if (containsUnsafeCharactersOrTraversal(trimmed)) {
            return false;
        }

        URI candidateUri;
        try {
            candidateUri = new URI(trimmed);
        } catch (URISyntaxException _) {
            return false;
        }

        if (candidateUri.getRawFragment() != null) {
            return false;
        }
        if (hasDotTraversalSegment(candidateUri.getRawPath()) || hasDotTraversalSegment(candidateUri.getPath())) {
            return false;
        }

        String candidateScheme = candidateUri.getScheme();
        String candidateHost = candidateUri.getHost();
        if (candidateScheme == null || candidateHost == null || candidateHost.isBlank()) {
            return false;
        }
        if (!"http".equalsIgnoreCase(candidateScheme) && !"https".equalsIgnoreCase(candidateScheme)) {
            return false;
        }
        int candidatePort = effectivePort(candidateUri);
        if (candidatePort == -1) {
            return false;
        }

        String lowerScheme = candidateScheme.toLowerCase(Locale.ROOT);
        String lowerHost = candidateHost.toLowerCase(Locale.ROOT);
        return allowedGitOrigins(vcsType, endpoint, apiUrl).stream()
                .anyMatch(origin -> origin.matches(lowerScheme, lowerHost, candidatePort));
    }

    public static List<String> allowedGitHosts(String vcsType, String endpoint, String apiUrl) {
        if (vcsType == null || vcsType.isBlank()) {
            return List.of();
        }
        Set<String> hosts = new LinkedHashSet<>();
        for (AllowedOrigin origin : allowedGitOrigins(vcsType, endpoint, apiUrl)) {
            hosts.add(origin.subdomainWildcard() ? "*" + origin.host() : origin.host());
        }
        return List.copyOf(hosts);
    }

    private static List<AllowedOrigin> allowedGitOrigins(String vcsType, String endpoint, String apiUrl) {
        List<AllowedOrigin> origins = new ArrayList<>();
        String normalizedType = vcsType.trim().toUpperCase(Locale.ROOT);
        boolean useDefaults = isBlank(endpoint) && isBlank(apiUrl);
        String resolvedEndpoint = useDefaults ? defaultEndpoint(normalizedType) : endpoint;
        String resolvedApiUrl = useDefaults ? defaultApiUrl(normalizedType) : apiUrl;

        addOrigin(origins, resolvedEndpoint, false);
        addOrigin(origins, resolvedApiUrl, true);
        if (("AZURE_DEVOPS".equals(normalizedType) || "AZURE_SP_MI".equals(normalizedType))
                && isAzureCloudOrigins(useDefaults, origins)) {
            origins.add(new AllowedOrigin("https", ".visualstudio.com", 443, true));
        }
        return origins;
    }

    private static boolean isAzureCloudOrigins(boolean useDefaults, List<AllowedOrigin> origins) {
        if (useDefaults) {
            return true;
        }
        return origins.stream().anyMatch(origin ->
                "dev.azure.com".equals(origin.host())
                        || "app.vssps.visualstudio.com".equals(origin.host())
                        || origin.host().endsWith(".visualstudio.com"));
    }

    private static void addOrigin(List<AllowedOrigin> origins, String url, boolean allowParentOfApiSubdomain) {
        if (isBlank(url)) {
            return;
        }
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (URISyntaxException _) {
            return;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()) {
            return;
        }
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return;
        }
        int port = effectivePort(uri);
        if (port == -1) {
            return;
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        String lowerHost = host.toLowerCase(Locale.ROOT);
        origins.add(new AllowedOrigin(lowerScheme, lowerHost, port, false));
        if (allowParentOfApiSubdomain && lowerHost.startsWith("api.") && lowerHost.length() > "api.".length()) {
            origins.add(new AllowedOrigin(lowerScheme, lowerHost.substring("api.".length()), port, false));
        }
    }

    private static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port != -1) {
            return port;
        }
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return 443;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            return 80;
        }
        return -1;
    }

    private static boolean containsUnsafeCharactersOrTraversal(String url) {
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0' || c == '\\') {
                return true;
            }
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("%2e%2e") || lower.contains("%5c") || lower.contains("%2f");
    }

    private static boolean hasDotTraversalSegment(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        for (String segment : path.split("/", -1)) {
            if ("..".equals(segment) || ".".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String defaultEndpoint(String type) {
        return switch (type) {
            case "GITHUB" -> "https://github.com";
            case "GITLAB" -> "https://gitlab.com";
            case "BITBUCKET" -> "https://bitbucket.org";
            case "AZURE_DEVOPS", "AZURE_SP_MI" -> "https://app.vssps.visualstudio.com";
            default -> null;
        };
    }

    private static String defaultApiUrl(String type) {
        return switch (type) {
            case "GITHUB" -> "https://api.github.com";
            case "GITLAB" -> "https://gitlab.com/api/v4";
            case "BITBUCKET" -> "https://api.bitbucket.org/2.0";
            case "AZURE_DEVOPS", "AZURE_SP_MI" -> "https://dev.azure.com";
            default -> null;
        };
    }

    private record AllowedOrigin(String scheme, String host, int port, boolean subdomainWildcard) {
        boolean matches(String candidateScheme, String candidateHost, int candidatePort) {
            if (!scheme.equals(candidateScheme) || port != candidatePort) {
                return false;
            }
            if (subdomainWildcard) {
                return candidateHost.endsWith(host) && candidateHost.length() > host.length();
            }
            return candidateHost.equals(host);
        }
    }
}
