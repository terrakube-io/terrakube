package io.terrakube.registry.service.module;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.controller.model.module.ModuleDetailsDTO;
import io.terrakube.registry.service.inspect.ModuleInspectorService;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.git.GitService;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.SharedModuleAccess.Publication;
import io.terrakube.registry.service.module.SharedModuleAccess.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Grant holders always use the registry proxy, even when the publisher uses direct storage. A
 * presigned URL would remain usable after revocation. Both readers use the same immutable bytes.
 */
@Service
@RequiredArgsConstructor
public class SharedModuleDownloads {
    private final SharedModuleAccess access;
    private final ModuleDownloadTicketService tickets;
    private final OpenRegistryProperties properties;
    private final ModuleService modules;
    private final GitService git;
    private final StorageService storage;
    private final ModuleArchiveHistory history;

    // Coalesce concurrent clones on this replica. Only the existence of an immutable object is cached.
    private final Cache<String, Boolean> prepared = Caffeine.newBuilder()
            .maximumSize(1000).expireAfterWrite(Duration.ofMinutes(1)).build();

    // Called only after normal publisher access is established or a matching owner ticket validated.
    public Publication publication(Address address, String version) {
        return access.publication(address.organization(), address.module(), address.provider(), version)
                .orElseGet(() -> new Publication(modules.isVersionRemoved(
                        address.organization(), address.module(), address.provider(), version), null));
    }

    public String publisherUrl(Tag tag) {
        Address address = tag.address();
        return String.join("/", properties.getHostname(), "terraform/modules/v1/download",
                address.organization(), address.module(), address.provider(), tag.version(), "module.zip");
    }

    public String publisherTicketUrl(Tag tag) {
        return publisherUrl(tag) + "?ticket=" + tickets.generateBoundTicket("tag", tag.address(), tag.version(), tag.binding());
    }

    public Optional<Tag> redeemPublisher(String ticket, Address address, String version) {
        return tickets.binding("tag", ticket, address, version)
                .flatMap(binding -> Optional.ofNullable(publication(address, version).tag())
                        .filter(tag -> tag.binding().equals(binding)));
    }

    public void preparePublisher(Tag tag) {
        prepare(tag);
        // A slow clone can finish after a tag change. It cannot overwrite another key. Do not
        // issue a new ticket or a direct storage link for the old key after this replica caught up.
        if (!tag.equals(publication(tag.address(), tag.version()).tag())) {
            throw new StorageUnavailableException("The module tag changed during preparation", null);
        }
    }

    public InputStream publisherArchive(Tag tag) {
        preparePublisher(tag);
        return read(tag);
    }

    @Cacheable(keyGenerator = "moduleRegistryKeys", cacheNames = CacheConfig.MODULE_DETAILS_CACHE, sync = true)
    public ModuleDetailsDTO publisherDetails(String organization, String module, String provider, Tag tag, String submodule) {
        return ModuleInspectorService.inspectArchive(publisherArchive(tag), submodule);
    }

    public Optional<List<String>> versions(Authentication authentication, Address address) {
        return access.versions(authentication, address);
    }

    public Optional<String> downloadPath(Authentication authentication, Address address, String version) {
        return access.resolve(authentication, address, version).map(release -> {
            prepare(release.tag());
            String ticket = tickets.generateBoundTicket("shared", address, version, release.binding());
            return String.join("/", properties.getHostname(), "terraform/modules/v1/download",
                    address.organization(), address.module(), address.provider(), version, "module.zip?ticket=" + ticket);
        });
    }

    public Optional<InputStream> redeem(String ticket, Address address, String version) {
        return tickets.binding("shared", ticket, address, version)
                .flatMap(binding -> access.redeem(address, version, binding))
                .map(release -> read(release.tag()));
    }

    public Optional<InputStream> archive(Authentication authentication, Address address, String version) {
        return access.resolve(authentication, address, version).flatMap(release -> {
            prepare(release.tag());
            // The grant or version may have changed during a slow checkout.
            return access.redeem(address, version, release.binding(), release.grantId())
                    .map(current -> read(current.tag()));
        });
    }

    private void prepare(Tag release) {
        prepared.get(release.key(), key -> {
            try {
                if (!storage.objectExists(key)) {
                    git.withModuleZip(modules.sharedSource(release),
                            file -> storage.writeObject(key, file.toPath(), "application/zip"));
                }
                history.remember(release);
                return true;
            } catch (IOException | RuntimeException ex) {
                throw new StorageUnavailableException("Could not prepare the shared module", ex);
            }
        });
    }

    private InputStream read(Tag release) {
        try {
            return storage.readObject(release.key())
                    .orElseThrow(() -> new IOException("Shared module archive is unavailable"));
        } catch (IOException | RuntimeException ex) {
            prepared.invalidate(release.key());
            throw new StorageUnavailableException("Could not read the shared module", ex);
        }
    }
}
