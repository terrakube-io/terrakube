package io.terrakube.api.plugin.provider.publish;

import java.util.regex.Pattern;

/**
 * The name rule for hosted providers: the form a provider type must have in a source address (lowercase letters,
 * digits and hyphens, no hyphen at either end), at most 32 characters, the length of the {@code provider.name}
 * column. Release file names embed it, so it must never need escaping.
 */
public final class ProviderNames {

    public static final int MAX_LENGTH = 32;

    private static final Pattern HOSTED_NAME = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?");

    private ProviderNames() {
    }

    public static boolean isValidHostedName(String name) {
        return name != null && HOSTED_NAME.matcher(name).matches();
    }

    public static String hostedNameRule() {
        return "Use 1 to " + MAX_LENGTH + " lowercase letters, digits and hyphens, not starting or ending with a hyphen.";
    }
}
