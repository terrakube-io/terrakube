package io.terrakube.common.storage;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** The API writes this object once. The registry only reads it after resolving a published module version. */
public final class ModulePreviewObject {

    public static final int MAX_ARCHIVE_BYTES = 32 * 1024 * 1024;
    private static final String UUID_SEGMENT = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final Pattern KEY = Pattern.compile("module-previews/" + UUID_SEGMENT + "/" + UUID_SEGMENT
            + "/[a-f0-9]{64}/module\\.zip");

    private ModulePreviewObject() {
    }

    public static String key(UUID organizationId, UUID moduleId, String sha256) {
        String key = "module-previews/" + Objects.requireNonNull(organizationId) + "/"
                + Objects.requireNonNull(moduleId) + "/" + sha256 + "/module.zip";
        if (!isKey(key)) {
            throw new IllegalArgumentException("Invalid module preview digest");
        }
        return key;
    }

    public static boolean isKey(String key) {
        return key != null && KEY.matcher(key).matches();
    }
}
