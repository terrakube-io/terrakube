package io.terrakube.registry.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReadMeServiceImplTest {

    @TempDir
    Path tempDir;

    private String userHome;

    @BeforeEach
    void useTempUserHome() {
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
    }

    @AfterEach
    void restoreUserHome() {
        System.setProperty("user.home", userHome);
    }

    @Test
    void readmeIsReturnedAndTempDirIsRemoved() throws IOException {
        byte[] module = zip(Map.of("main.tf", "variable \"name\" {}", "README.md", "# Module"));

        String content = new ReadMeServiceImpl().getContent(new ByteArrayInputStream(module));

        assertThat(content).isEqualTo(base64("# Module\n"));
        assertThat(readmeDirectory().listFiles()).isEmpty();
    }

    @Test
    void moduleWithoutReadmeReturnsPlaceholderAndTempDirIsRemoved() throws IOException {
        byte[] module = zip(Map.of("main.tf", "variable \"name\" {}"));

        String content = new ReadMeServiceImpl().getContent(new ByteArrayInputStream(module));

        assertThat(content).isEqualTo(base64("NO README FILE"));
        assertThat(readmeDirectory().listFiles()).isEmpty();
    }

    @Test
    void invalidModuleZipThrowsAndTempDirIsRemoved() {
        byte[] module = "not a zip".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> new ReadMeServiceImpl().getContent(new ByteArrayInputStream(module)))
                .isInstanceOf(RuntimeException.class);
        assertThat(readmeDirectory().listFiles()).isEmpty();
    }

    private File readmeDirectory() {
        return tempDir.resolve("home/.terraform-spring-boot/readme").toFile();
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
