package io.terrakube.api.plugin.provider.publish;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Temporary files for uploaded release files and documentation archives. The system temp directory is shared, so each
 * file is created readable and writable by its owner only: another local user cannot read or replace an upload
 * between the check and the copy to storage.
 */
final class PrivateTempFiles {

    private static final FileAttribute<Set<PosixFilePermission>> OWNER_ONLY =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    private PrivateTempFiles() {
    }

    static Path create(String prefix, String suffix) throws IOException {
        return Files.createTempFile(prefix, suffix, OWNER_ONLY);
    }
}
