package io.terrakube.registry.service.mirror;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Module pull-through. Clients point the {@code modules.v1} service of an upstream registry host (with a
 * {@code host} block in the CLI configuration) at this registry, so every registry module, including the ones other
 * modules call, resolves here without being published in Terrakube first.
 *
 * <ul>
 *   <li>Version lists come from the upstream, through {@link UpstreamMetadata}: fresh while the upstream answers,
 *   the last stored copy while it fails.</li>
 *   <li>On the first download of a version the module source the upstream names is fetched, packed as a zip with
 *   the module package at its root, and stored with its subdirectory. Later downloads never contact the upstream.</li>
 * </ul>
 *
 * The module source the upstream names is fetched by {@link ModuleSourceFetcher}: git over https from any host, or
 * an https archive. Sources that need credentials are refused.
 */
@Slf4j
@Service
public class ModuleMirrorService {

    static final String PREFIX = "module-mirror/";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern HOSTNAME = Pattern.compile("[a-z0-9][a-z0-9.-]{0,252}");
    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.+-]{0,63}");

    private final StorageService storageService;
    private final MirrorDownloadGuard guard;
    private final MirrorProperties properties;
    private final UpstreamMetadata metadata;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CompletableFuture<String>> inflight = new ConcurrentHashMap<>();
    private final Semaphore fetchPermits;
    long fetchPermitWaitMillis = 10_000;
    final ModuleSourceFetcher fetcher;

    public ModuleMirrorService(StorageService storageService, MirrorDownloadGuard guard, MirrorProperties properties,
            UpstreamMetadata metadata) {
        this.storageService = storageService;
        this.guard = guard;
        this.properties = properties;
        this.metadata = metadata;
        this.fetchPermits = new Semaphore(properties.getMaxConcurrentFetches());
        this.fetcher = new ModuleSourceFetcher(guard, properties);
    }

    public boolean isEnabled() {
        return properties.isModulesEnabled();
    }

    public static boolean isValidModule(String hostname, String namespace, String name, String provider) {
        return HOSTNAME.matcher(hostname).matches() && !hostname.contains("..") && NAME.matcher(namespace).matches()
                && NAME.matcher(name).matches() && NAME.matcher(provider).matches();
    }

    public static boolean isValidVersion(String version) {
        return VERSION.matcher(version).matches() && !version.contains("..");
    }

    /** The versions the upstream lists for the module. Empty when the host is not an upstream or has no such module. */
    public Optional<List<String>> versions(String hostname, String namespace, String name, String provider) {
        Optional<URI> upstream = upstreamFor(hostname);
        if (upstream.isEmpty()) {
            return Optional.empty();
        }
        URI uri = metadata.serviceBase(upstream.get(), "modules.v1")
                .resolve(namespace + "/" + name + "/" + provider + "/versions");
        return metadata.get(uri).map(this::parse).map(body -> {
            List<String> versions = new ArrayList<>();
            for (JsonNode module : body.path("modules")) {
                for (JsonNode version : module.path("versions")) {
                    String value = version.path("version").asText("");
                    if (isValidVersion(value)) {
                        versions.add(value);
                    }
                }
            }
            return versions;
        });
    }

    /**
     * Makes sure the version's archive is stored, fetching it on first use, and returns the subdirectory of the
     * module inside it ("" for the root). Empty when the upstream has no such version.
     */
    public Optional<String> ensureStored(String hostname, String namespace, String name, String provider, String version) {
        String base = directory(hostname, namespace, name, provider) + version;
        Optional<String> stored = readSubdir(base);
        if (stored.isPresent()) {
            return stored;
        }
        Optional<URI> upstream = upstreamFor(hostname);
        if (upstream.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(fetchOnce(base, () -> withFetchPermit(base,
                () -> fetchAndStore(upstream.get(), base, namespace, name, provider, version))));
    }

    /** Storage key of a stored archive. */
    public String archiveKey(String hostname, String namespace, String name, String provider, String version) {
        return directory(hostname, namespace, name, provider) + version + ".zip";
    }

    private Optional<URI> upstreamFor(String hostname) {
        if (!properties.isModulesEnabled()) {
            return Optional.empty();
        }
        return properties.getUpstreams().stream().filter(upstream -> hostname.equalsIgnoreCase(upstream.getHost())).findFirst();
    }

    private static String directory(String hostname, String namespace, String name, String provider) {
        return PREFIX + hostname + "/" + namespace + "/" + name + "/" + provider + "/";
    }

    /** The stored {version}.json is written after the zip, so its presence means the archive is complete. */
    private Optional<String> readSubdir(String base) {
        return storageService.readObject(base + ".json").map(in -> {
            try (in) {
                return objectMapper.readTree(in).path("subdir").asText("");
            } catch (IOException e) {
                throw new StorageUnavailableException("Failed to read " + base + ".json", e);
            }
        });
    }

    /** Null when the upstream has no such version. */
    private String fetchAndStore(URI upstream, String base, String namespace, String name, String provider, String version) {
        Optional<String> already = readSubdir(base);
        if (already.isPresent()) {
            return already.get();
        }
        URI download = metadata.serviceBase(upstream, "modules.v1")
                .resolve(namespace + "/" + name + "/" + provider + "/" + version + "/download");
        Optional<String> location = guard.getModuleLocation(download);
        if (location.isEmpty()) {
            return null;
        }
        ModuleSourceFetcher.Source source = ModuleSourceFetcher.parse(location.get(), download);
        Path repacked = null;
        Path manifest = null;
        try {
            repacked = Files.createTempFile("module-mirror", ".zip");
            manifest = Files.createTempFile("module-mirror", ".json");
            fetcher.fetch(source, repacked);
            ObjectNode info = objectMapper.createObjectNode();
            info.put("subdir", source.subdir());
            info.put("source", location.get());
            Files.writeString(manifest, info.toString(), StandardCharsets.UTF_8);
            storageService.writeObject(base + ".zip", repacked, "application/zip");
            storageService.writeObject(base + ".json", manifest, "application/json");
            log.info("Stored mirrored module {} from {}", base, location.get());
            return source.subdir();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deleteQuietly(repacked);
            deleteQuietly(manifest);
        }
    }

    private String fetchOnce(String key, Supplier<String> fetch) {
        CompletableFuture<String> mine = new CompletableFuture<>();
        CompletableFuture<String> running = inflight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
        }
        try {
            String result = fetch.get();
            mine.complete(result);
            return result;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(key, mine);
        }
    }

    private String withFetchPermit(String key, Supplier<String> fetch) {
        try {
            if (!fetchPermits.tryAcquire(fetchPermitWaitMillis, TimeUnit.MILLISECONDS)) {
                throw new MirrorBusyException("All " + properties.getMaxConcurrentFetches()
                        + " module pull-through fetch slots are busy, not fetching " + key);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MirrorBusyException("Interrupted waiting for a module pull-through fetch slot for " + key);
        }
        try {
            return fetch.get();
        } finally {
            fetchPermits.release();
        }
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new MirrorUpstreamException("Invalid module versions JSON document", e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Could not delete temporary file {}", path);
        }
    }
}
