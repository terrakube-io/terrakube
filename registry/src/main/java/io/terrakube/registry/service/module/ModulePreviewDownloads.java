package io.terrakube.registry.service.module;

import io.terrakube.common.storage.ModulePreviewObject;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;
import io.terrakube.registry.service.search.RegistryPathValidator;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A preview is an immutable archive in the publishing organisation. A tag with a similar spelling
 * stays a tag. Never try Git, a presigned URL or the ordinary path cache for a missing snapshot.
 */
@Service
@RequiredArgsConstructor
public class ModulePreviewDownloads {
    private static final Pattern CANDIDATE = Pattern.compile(
            "[0-9]+\\.[0-9]+\\.[0-9]+-preview\\.[a-z][a-z0-9-]{0,23}\\.g[0-9a-f]{12}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final String SEARCH = """
            query ($owner: String, $module: String, $release: String) {
              organization(filter: $owner) { edges { node {
                id name
                module(filter: $module) { edges { node {
                  id name provider
                  version(filter: $release) { edges { node {
                    id version status gitTag commit previewBranch previewSha256
                  } } }
                } } }
              } } }
            }
            """;

    private final RegistryModuleCatalogClient catalog;
    private final ModuleAuthorizationService authorization;
    private final ModuleDownloadTicketService tickets;
    private final OpenRegistryProperties properties;
    private final StorageService storage;

    private record Snapshot(UUID owner, UUID id, String digest, String key) {
        String binding() {
            return sha256((key + "/" + id).getBytes(StandardCharsets.UTF_8));
        }
    }

    public Optional<String> downloadPath(Authentication caller, Address address, String version) {
        return owned(caller, address, version).map(snapshot -> {
            String ticket = tickets.generateBoundTicket("preview", address, version, snapshot.binding());
            return String.join("/", properties.getHostname(), "terraform/modules/v1/download",
                    address.organization(), address.module(), address.provider(), version, "module.zip?ticket=" + ticket);
        });
    }

    public Optional<byte[]> archive(Authentication caller, Address address, String version) {
        return owned(caller, address, version).map(this::read);
    }

    public Optional<byte[]> redeem(String ticket, Address address, String version) {
        return tickets.binding("preview", ticket, address, version)
                .flatMap(binding -> snapshot(address, version).filter(s -> s.binding().equals(binding)))
                .map(this::read);
    }

    // An ordinary download ticket for a tag must never grant access to a later snapshot of the same name.
    public boolean isSnapshot(Address address, String version) {
        return snapshot(address, version).isPresent();
    }

    private Optional<Snapshot> owned(Authentication caller, Address address, String version) {
        return snapshot(address, version).map(snapshot -> {
            boolean allowed = authorization.moduleReader(caller)
                    .filter(identity -> authorization.hasLiveMembership(identity, snapshot.owner().toString())).isPresent();
            if (!allowed) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            return snapshot;
        });
    }

    private Optional<Snapshot> snapshot(Address address, String version) {
        if (!address.valid() || !RegistryPathValidator.isValidVersion(version)
                || !CANDIDATE.matcher(version).matches()) {
            return Optional.empty();
        }
        try {
            var result = catalog.search(new Query(SEARCH, Map.of(
                    "owner", "name==" + address.organization(),
                    "module", "name==" + address.module() + ";provider==" + address.provider(),
                    "release", "version==" + version + ";status!=removed")));
            if (result == null || result.data() == null || (result.errors() != null && !result.errors().isEmpty())) {
                throw new IllegalStateException("Incomplete module catalog response");
            }
            var owner = only(result.data().organization());
            var module = only(owner.module());
            var release = only(module.version());
            if (owner.id() == null || !address.organization().equals(owner.name())
                    || module.id() == null || !address.module().equals(module.name())
                    || !address.provider().equals(module.provider())
                    || release.id() == null || !version.equals(release.version())
                    || !("active".equals(release.status()) || "deprecated".equals(release.status()))) {
                throw missing();
            }
            if (release.previewBranch() == null && release.previewSha256() == null && release.gitTag() != null) {
                return Optional.empty();
            }
            if (release.gitTag() != null || release.previewBranch() == null || release.previewBranch().isBlank()
                    || release.commit() == null || !COMMIT.matcher(release.commit()).matches()
                    || !version.endsWith(".g" + release.commit().substring(0, 12))) {
                throw missing();
            }
            String key = ModulePreviewObject.key(owner.id(), module.id(), release.previewSha256());
            return Optional.of(new Snapshot(owner.id(), release.id(), release.previewSha256(), key));
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new StorageUnavailableException("Unable to confirm module preview metadata", ex);
        }
    }

    private static <T> T only(Connection<T> connection) {
        if (connection == null || connection.edges() == null || connection.edges().size() != 1
                || connection.edges().getFirst() == null || connection.edges().getFirst().node() == null) {
            throw missing();
        }
        return connection.edges().getFirst().node();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Module preview not found.");
    }

    private byte[] read(Snapshot snapshot) {
        // Check all bytes before sending anything, including on a direct authenticated request.
        try (var input = storage.readObject(snapshot.key())
                .orElseThrow(() -> new IOException("Missing preview archive"))) {
            byte[] data = input.readNBytes(ModulePreviewObject.MAX_ARCHIVE_BYTES + 1);
            if (data.length == 0 || data.length > ModulePreviewObject.MAX_ARCHIVE_BYTES
                    || !sha256(data).equals(snapshot.digest())) {
                throw new IOException("Invalid preview archive");
            }
            return data;
        } catch (RuntimeException | IOException ex) {
            throw new StorageUnavailableException("Unable to verify the module preview archive", ex);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
