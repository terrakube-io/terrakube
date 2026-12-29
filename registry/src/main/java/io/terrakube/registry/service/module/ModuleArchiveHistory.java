package io.terrakube.registry.service.module;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.SharedModuleAccess.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/**
 * A durable, write-once marker prevents reverting to an older name-only archive when the last
 * grant is revoked. Never use it to authorise a reader. Keep this prefix out of ZIP cache cleanup.
 */
@Service
@RequiredArgsConstructor
public class ModuleArchiveHistory {
    private final StorageService storage;
    private final Cache<String, Boolean> marked = Caffeine.newBuilder().maximumSize(10_000).build();

    private static String key(UUID publisherId, UUID moduleId) {
        return "module-sharing/" + publisherId + "/" + moduleId + "/archive-v1";
    }

    // One existence check per private module, across all its versions. The cache key includes the
    // address generation, so a change hint expires an old negative immediately on each replica.
    @Cacheable(keyGenerator = "moduleRegistryKeys", cacheNames = CacheConfig.MODULE_ARCHIVE_HISTORY_CACHE, sync = true)
    public boolean previouslyShared(String organization, String module, String provider, UUID publisherId, UUID moduleId) {
        String marker = key(publisherId, moduleId);
        if (marked.getIfPresent(marker) != null) {
            return true;
        }
        if (!storage.objectExists(marker)) {
            return false;
        }
        marked.put(marker, true);
        return true;
    }

    public void remember(Tag tag) {
        marked.get(key(tag.publisherId(), tag.moduleId()), marker -> {
            if (!storage.objectExists(marker)) {
                try {
                    var file = Files.createTempFile("module-sharing-", ".marker",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                    try {
                        Files.writeString(file, "archive-v1\n");
                        storage.writeObject(marker, file, "text/plain");
                    } finally {
                        Files.deleteIfExists(file);
                    }
                } catch (IOException ex) {
                    throw new StorageUnavailableException("Could not record module archive format", ex);
                }
            }
            return true;
        });
    }
}
