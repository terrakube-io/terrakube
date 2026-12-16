package io.terrakube.api.plugin.provider.publish;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Checks that a spooled platform package is a zip archive holding the provider's executable. Only the archive's
 * central directory is read: nothing is extracted, so a hostile archive cannot fill memory or disk.
 */
@Component
public class PackageInspector {

    private static final int MAX_ENTRIES_SCANNED = 10_000;

    /** @throws ProviderPublishException 422 {@code not_a_provider_package} */
    public void inspect(Path zip, String provider, String fileName) {
        String executable = "terraform-provider-" + provider;
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            Enumeration<? extends ZipEntry> entries = archive.entries();
            int scanned = 0;
            while (entries.hasMoreElements() && scanned++ < MAX_ENTRIES_SCANNED) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                String baseName = name.substring(name.lastIndexOf('/') + 1);
                if (baseName.equals(executable) || baseName.startsWith(executable + "_") || baseName.startsWith(executable + ".")) {
                    return;
                }
            }
        } catch (IOException | RuntimeException _) {
            throw ProviderPublishException.unprocessable("not_a_provider_package",
                    fileName + " is not a zip archive.", fileName);
        }
        throw ProviderPublishException.unprocessable("not_a_provider_package", fileName
                + " does not contain the provider executable " + executable + "_v{version}.", fileName);
    }
}
