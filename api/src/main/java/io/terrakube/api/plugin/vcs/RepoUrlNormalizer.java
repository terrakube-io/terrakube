package io.terrakube.api.plugin.vcs;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;

public final class RepoUrlNormalizer {

    private static final Locale TURKISH = Locale.forLanguageTag("tr");
    private static final Locale LITHUANIAN = Locale.forLanguageTag("lt");

    private RepoUrlNormalizer() {
    }

    public static String normalize(String url) {
        // Webhook registrations are persisted. Keep their existing normalization on upgrade.
        return normalize(url, Locale.getDefault());
    }

    private static String normalize(String url, Locale locale) {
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

        normalized = normalized.toLowerCase(locale);
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.endsWith(".git")) {
            normalized = normalized.substring(0, normalized.length() - 4);
        }
        return normalized;
    }

    /** A module write and the backfill must agree, regardless of the replica's locale. */
    public static String sourceLookupKey(String source) {
        return lookupKey(normalize(source, Locale.ROOT));
    }

    /**
     * The persisted webhook URL has already been normalized. Older Turkish/Azeri and Lithuanian
     * registrations can have different dotted letters, and Turkish ".GIT" became ".gıt" instead
     * of being stripped. Fold these differences for candidate selection only. Always check the
     * original source with matchesSource before using a row, including repositories named *.git.
     */
    public static String lookupKey(String normalizedUrl) {
        if (normalizedUrl == null) {
            return null;
        }
        // Fold before decomposing. NFD can reorder a combining mark such as U+0345 before
        // Character.toUpperCase has mapped it to the same letter as a literal Greek iota.
        String caseFolded = normalizedUrl.codePoints()
                .map(Character::toUpperCase)
                .map(Character::toLowerCase)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
        String folded = Normalizer.normalize(caseFolded, Normalizer.Form.NFD).replace("\u0307", "");
        int end = folded.length();
        while (folded.startsWith(".git", end - 4)) {
            end -= 4;
        }
        // A digest fits the SQL Server index even when lowercasing expands a 1024-byte source.
        try {
            byte[] key = folded.substring(0, end).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    public static boolean matchesSource(String normalizedUrl, String source) {
        return normalizedUrl != null && (normalizedUrl.equalsIgnoreCase(normalize(source, Locale.ROOT))
                || normalizedUrl.equalsIgnoreCase(normalize(source, TURKISH))
                || normalizedUrl.equalsIgnoreCase(normalize(source, LITHUANIAN)));
    }
}
