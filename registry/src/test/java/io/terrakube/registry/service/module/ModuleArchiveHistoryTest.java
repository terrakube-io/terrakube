package io.terrakube.registry.service.module;

import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.service.module.SharedModuleAccess.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class ModuleArchiveHistoryTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsTheMarkerPrivateAndCleansItUpEvenOnFailure(boolean fail) {
        var storage = mock(StorageService.class);
        var history = new ModuleArchiveHistory(storage);
        var tag = new Tag(null, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "1.0.0", "v1.0.0", "a".repeat(40), null);
        var path = new AtomicReference<Path>();
        doAnswer(call -> {
            Path file = call.getArgument(1, Path.class);
            path.set(file);
            assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.readString(file)).isEqualTo("archive-v1\n");
            if (fail) {
                throw new IllegalStateException("storage unavailable");
            }
            return null;
        }).when(storage).writeObject(startsWith("module-sharing/"), any(), eq("text/plain"));

        if (fail) {
            assertThatThrownBy(() -> history.remember(tag)).isInstanceOf(IllegalStateException.class);
        } else {
            history.remember(tag);
        }
        assertThat(path.get()).isNotNull().doesNotExist();
    }
}
