package io.terrakube.api.plugin.storage.local;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.spi.FileSystemProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalRegistryObjectsTest {

    private static final String KEY = "providers/o/p/v/terraform-provider-x_1.0.0_linux_amd64.zip";

    @TempDir
    Path home;

    private String originalHome;
    private final LocalStorageTypeServiceImpl service =
            new LocalStorageTypeServiceImpl(new StorageRetryMetrics(new SimpleMeterRegistry()));

    @BeforeEach
    void useTemporaryHome() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", originalHome);
    }

    @Test
    void writesWhereTheRegistryReadsAndReplaces() throws Exception {
        Path source = Files.writeString(home.resolve("upload.zip"), "first");
        service.writeRegistryObject(KEY, source, "application/zip");
        Files.writeString(source, "second");
        service.writeRegistryObject(KEY, source, "application/zip");

        Path stored = home.resolve(".terraform-spring-boot/local/" + KEY);
        assertThat(stored).hasContent("second");
        assertThat(service.registryObjectExists(KEY)).isTrue();
        try (var siblings = Files.list(stored.getParent())) {
            assertThat(siblings).containsExactly(stored);
        }
    }

    @Test
    void replacesInPlaceWhereTheFileSystemCannotRenameAtomically() throws Exception {
        FileSystemProvider provider = mock(FileSystemProvider.class);
        FileSystem fileSystem = mock(FileSystem.class);
        when(fileSystem.provider()).thenReturn(provider);
        Path temporary = mock(Path.class);
        Path target = mock(Path.class);
        when(temporary.getFileSystem()).thenReturn(fileSystem);
        when(target.getFileSystem()).thenReturn(fileSystem);
        doThrow(new AtomicMoveNotSupportedException("a", "b", "not supported")).when(provider)
                .move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        assertThat(LocalStorageTypeServiceImpl.moveIntoPlace(temporary, target)).isSameAs(target);
        verify(provider).move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    void missingObjectDoesNotExist() {
        assertThat(service.registryObjectExists(KEY)).isFalse();
    }

    @Test
    void deletesOnlyThePrefix() throws Exception {
        Path source = Files.writeString(home.resolve("upload.zip"), "zip");
        service.writeRegistryObject("providers/o/p/v1/a.zip", source, null);
        service.writeRegistryObject("providers/o/p/v2/a.zip", source, null);

        service.deleteRegistryObjects("providers/o/p/v1/");
        service.deleteRegistryObjects("providers/o/p/missing/");

        assertThat(service.registryObjectExists("providers/o/p/v1/a.zip")).isFalse();
        assertThat(service.registryObjectExists("providers/o/p/v2/a.zip")).isTrue();
    }

    @Test
    void refusesKeysThatLeaveTheProviderArea() {
        assertThatThrownBy(() -> service.deleteRegistryObjects("providers/../modules/"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.writeRegistryObject("modules/o/m/p/module.zip", home, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
