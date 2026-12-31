package io.terrakube.executor.service.workspace;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;

/**
 * An SSH private key that exists only while a trusted clone or Terraform init is running.
 * The directory is deliberately outside the workspace returned to repository-controlled code.
 */
public final class TemporarySshKey implements AutoCloseable {

    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE);
    private static final Set<PosixFilePermission> FILE_PERMISSIONS = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE);
    private static final char[] RSA_HEADER = "-----BEGIN RSA PRIVATE KEY-----".toCharArray();

    private final Path directory;
    private final Path key;

    private TemporarySshKey(Path directory, Path key) {
        this.directory = directory;
        this.key = key;
    }

    public static TemporarySshKey create(String privateKey) throws IOException {
        if (privateKey == null || privateKey.isBlank()) {
            throw new IOException("SSH private key is required");
        }
        char[] characters = privateKey.toCharArray();
        try {
            return create(characters);
        } finally {
            Arrays.fill(characters, '\0');
        }
    }

    public static TemporarySshKey create(char[] privateKey) throws IOException {
        if (privateKey == null || privateKey.length == 0) {
            throw new IOException("SSH private key is required");
        }
        Path directory = Files.createTempDirectory("terrakube-ssh-",
                PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
        try {
            String fileName = startsWith(privateKey, RSA_HEADER) ? "id_rsa" : "id_ed25519";
            Path key = directory.resolve(fileName);
            // Create with owner-only permissions and write through the same descriptor.
            try (var channel = Files.newByteChannel(key, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                         PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
                 Writer writer = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
                writer.write(privateKey);
                writer.write('\n');
            }
            return new TemporarySshKey(directory, key);
        } catch (IOException | RuntimeException error) {
            try {
                delete(directory);
            } catch (IOException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    public File directory() {
        return directory.toFile();
    }

    public File file() {
        return key.toFile();
    }

    @Override
    public void close() throws IOException {
        delete(directory);
    }

    private static boolean startsWith(char[] value, char[] prefix) {
        if (value.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (value[index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    private static void deleteEntry(Path file) throws IOException {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                overwrite(file);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void overwrite(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer zeros = ByteBuffer.allocate(4096);
            long remaining = channel.size();
            while (remaining > 0) {
                zeros.clear().limit((int) Math.min(remaining, zeros.capacity()));
                int written = channel.write(zeros);
                if (written == 0) {
                    throw new IOException("Unable to overwrite temporary SSH file");
                }
                remaining -= written;
            }
            channel.force(false);
        }
    }

    private static void delete(Path directory) throws IOException {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        IOException failure = null;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    deleteEntry(path);
                } catch (IOException error) {
                    if (failure == null) {
                        failure = error;
                    } else {
                        failure.addSuppressed(error);
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
