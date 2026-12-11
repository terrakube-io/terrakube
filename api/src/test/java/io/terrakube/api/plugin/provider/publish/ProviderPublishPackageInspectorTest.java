package io.terrakube.api.plugin.provider.publish;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderPublishPackageInspectorTest {

    @TempDir
    Path dir;

    private final PackageInspector inspector = new PackageInspector();

    static Path zip(Path dir, String name, String... entries) throws IOException {
        Path file = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write("binary".getBytes());
                zip.closeEntry();
            }
        }
        return file;
    }

    @Test
    void zipWithTheExecutablePasses() throws IOException {
        assertThatCode(() -> inspector.inspect(zip(dir, "a.zip", "LICENSE", "terraform-provider-internal_v1.0.0"), "internal", "a.zip"))
                .doesNotThrowAnyException();
        assertThatCode(() -> inspector.inspect(zip(dir, "b.zip", "terraform-provider-internal_v1.0.0.exe"), "internal", "b.zip"))
                .doesNotThrowAnyException();
    }

    @Test
    void fileThatIsNotAZipIsRefused() throws IOException {
        Path file = Files.writeString(dir.resolve("c.zip"), "not a zip");
        assertThatThrownBy(() -> inspector.inspect(file, "internal", "c.zip"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("not a zip archive")
                .extracting("code").isEqualTo("not_a_provider_package");
    }

    @Test
    void zipWithoutTheExecutableIsRefused() throws IOException {
        Path file = zip(dir, "d.zip", "README.md", "terraform-provider-other_v1.0.0", "terraform-provider-internalx_v1");
        assertThatThrownBy(() -> inspector.inspect(file, "internal", "d.zip"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("terraform-provider-internal_v{version}")
                .extracting("code").isEqualTo("not_a_provider_package");
    }
}
