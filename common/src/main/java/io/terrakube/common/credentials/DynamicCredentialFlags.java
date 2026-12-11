package io.terrakube.common.credentials;

import java.util.Map;

/** Preserves presence-based opt-in while allowing an explicit false to disable credentials. */
public final class DynamicCredentialFlags {
    private DynamicCredentialFlags() {}

    public static boolean isEnabled(Map<String, String> environment, String key) {
        String value = environment.get(key);
        return environment.containsKey(key) && (value == null || !"false".equalsIgnoreCase(value.trim()));
    }
}
