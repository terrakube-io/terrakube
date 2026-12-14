package io.terrakube.common.routing;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

public final class RemoteContentSource {
    private static final Pattern CONTENT_PATH = Pattern.compile(
            "/remote/tfe/v2/configuration-versions/[a-fA-F0-9-]+/terraformContent\\.tar\\.gz");

    private RemoteContentSource() {
    }

    public static boolean matchesApiBase(String source, String apiBaseUrl) {
        URI base = parseHttpUrl(apiBaseUrl);
        return base != null && matches(source, base, base.getRawPath());
    }

    // The executor client may have a service-specific base path. Its origin also serves legacy downloads.
    public static boolean matchesLegacyClientOrigin(String source, String clientUrl) {
        URI origin = parseHttpUrl(clientUrl);
        return origin != null && matches(source, origin, "");
    }

    private static boolean matches(String source, URI base, String prefix) {
        if (!prefix.isEmpty() && !"/api".equals(prefix)) {
            return false;
        }
        URI url = parseHttpUrl(source);
        if (url == null || !base.getScheme().equalsIgnoreCase(url.getScheme())
                || !base.getHost().equalsIgnoreCase(url.getHost())
                || effectivePort(base) != effectivePort(url)) {
            return false;
        }
        String path = url.getRawPath();
        return path.startsWith(prefix) && CONTENT_PATH.matcher(path.substring(prefix.length())).matches();
    }

    private static URI parseHttpUrl(String value) {
        if (value == null) {
            return null;
        }
        try {
            URI uri = new URI(value.trim());
            return isHttpUrl(uri) ? uri : null;
        } catch (URISyntaxException _) {
            return null;
        }
    }

    private static boolean isHttpUrl(URI uri) {
        return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null && uri.getRawFragment() == null
                && !uri.getRawAuthority().endsWith(":") && uri.getPort() <= 65535;
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
