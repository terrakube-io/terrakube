package io.terrakube.api.plugin.scheduler.provider;

import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.repository.ProviderImplementationRepository;
import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Quartz creates the job. Keep transactions on a Spring bean, with no registry I/O inside them. */
@Service
@RequiredArgsConstructor
public class ProviderRefreshTransactions {
    private final ProviderRepository providers;
    private final ProviderVersionRepository versions;
    private final ProviderImplementationRepository implementations;
    private final RegistryChangeFeed registryChanges;
    private final EntityManager entityManager;

    record Source(UUID id, UUID organization, String namespace, String name) {
        private static final Pattern SEGMENT = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]*");

        static Optional<Source> of(Provider provider) {
            if (provider.isHosted() || !provider.isImported() || provider.getOrganization() == null
                    || provider.getName() == null || !SEGMENT.matcher(provider.getName()).matches()
                    || provider.getRegistryNamespace() == null || !SEGMENT.matcher(provider.getRegistryNamespace()).matches()) {
                return Optional.empty();
            }
            return Optional.of(new Source(provider.getId(), provider.getOrganization().getId(),
                    provider.getRegistryNamespace(), provider.getName()));
        }
    }

    record Platform(String os, String arch) {}
    record Inventory(Source source, Set<String> removed, Map<String, Set<Platform>> installed) {}
    record DownloadedPlatform(String version, String protocols, Implementation metadata) {}

    @Transactional(readOnly = true)
    public Optional<Inventory> load(UUID id) {
        return providers.findById(id).flatMap(Source::of).map(source -> {
            Set<String> removed = new HashSet<>();
            Map<String, Set<Platform>> installed = new HashMap<>();
            for (var row : versions.importedPlatforms(id)) {
                if (row.status() == VersionStatus.removed) {
                    removed.add(row.version());
                } else {
                    // Keep empty versions in the snapshot so we can recognise a concurrent delete.
                    var platforms = installed.computeIfAbsent(row.version(), ignored -> new HashSet<>());
                    if (row.os() != null && row.arch() != null) {
                        platforms.add(new Platform(row.os(), row.arch()));
                    }
                }
            }
            return new Inventory(source, removed, installed);
        });
    }

    @Transactional
    public int store(Inventory inventory, List<DownloadedPlatform> packages) {
        Source source = inventory.source();
        if (packages.isEmpty() || providers.lockImport(source.id()).isEmpty()) return 0;
        var provider = providers.findById(source.id()).orElse(null);
        if (provider == null || Source.of(provider).filter(source::equals).isEmpty()) return 0;

        // Another writer may have added the package or removed the version while we fetched metadata.
        var numbers = packages.stream().map(DownloadedPlatform::version).distinct().toList();
        Map<String, Version> current = new HashMap<>();
        Map<String, Map<Platform, Implementation>> installed = new HashMap<>();
        for (var row : versions.findImportTargets(source.id(), numbers)) {
            current.put(row.getVersionNumber(), row);
            var platforms = new HashMap<Platform, Implementation>();
            for (var implementation : row.getImplementation()) {
                platforms.put(new Platform(implementation.getOs(), implementation.getArch()), implementation);
            }
            installed.put(row.getVersionNumber(), platforms);
        }

        int added = 0;
        for (var item : packages) {
            if (inventory.installed().containsKey(item.version()) && !current.containsKey(item.version())) {
                continue;
            }
            var version = current.computeIfAbsent(item.version(), number -> {
                var created = new Version();
                created.setProvider(provider);
                created.setVersionNumber(number);
                created.setProtocols(item.protocols());
                return versions.save(created);
            });
            var metadata = item.metadata();
            if (version.getStatus() == VersionStatus.removed) continue;
            var existing = installed.computeIfAbsent(item.version(), ignored -> new HashMap<>())
                    .putIfAbsent(new Platform(metadata.getOs(), metadata.getArch()), metadata);
            if (existing != null) {
                if (repairMissingKey(existing, metadata)) added++;
                continue;
            }
            metadata.setVersion(version);
            implementations.save(metadata);
            added++;
        }
        if (added > 0) {
            registryChanges.provider(provider.getOrganization().getName(), source.name());
        }
        return added;
    }

    // Do not swap the artifact, its signing identity or the download location on an old release.
    // A valid key may have been added by a manager while we were fetching the public metadata.
    private boolean repairMissingKey(Implementation stored, Implementation incoming) {
        if (stored.getAsciiArmor() != null && !stored.getAsciiArmor().isBlank()) return false;
        entityManager.refresh(stored, LockModeType.PESSIMISTIC_WRITE);
        if ((stored.getAsciiArmor() != null && !stored.getAsciiArmor().isBlank())
                || !incoming.getOs().equals(stored.getOs()) || !incoming.getArch().equals(stored.getArch())
                || !incoming.getFilename().equals(stored.getFilename())
                || !incoming.getShasum().equalsIgnoreCase(stored.getShasum())
                || !incoming.getDownloadUrl().equals(stored.getDownloadUrl())
                || !incoming.getShasumsUrl().equals(stored.getShasumsUrl())
                || !incoming.getShasumsSignatureUrl().equals(stored.getShasumsSignatureUrl())
                || (stored.getKeyId() != null && !stored.getKeyId().isBlank()
                    && !stored.getKeyId().equalsIgnoreCase(incoming.getKeyId()))) {
            return false;
        }
        stored.setAsciiArmor(incoming.getAsciiArmor());
        if (stored.getKeyId() == null || stored.getKeyId().isBlank()) stored.setKeyId(incoming.getKeyId());
        return true;
    }
}
