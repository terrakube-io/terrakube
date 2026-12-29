package io.terrakube.api.plugin.scheduler.provider;

import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.repository.ProviderImplementationRepository;
import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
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
        Map<String, Set<Platform>> installed = new HashMap<>();
        for (var row : versions.findImportTargets(source.id(), numbers)) {
            current.put(row.getVersionNumber(), row);
            var platforms = new HashSet<Platform>();
            for (var implementation : row.getImplementation()) {
                platforms.add(new Platform(implementation.getOs(), implementation.getArch()));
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
            if (version.getStatus() == VersionStatus.removed || !installed
                    .computeIfAbsent(item.version(), ignored -> new HashSet<>())
                    .add(new Platform(metadata.getOs(), metadata.getArch()))) {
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
}
