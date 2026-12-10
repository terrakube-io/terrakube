package io.terrakube.registry.service.mirror;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Upstream registry metadata (service discovery, version lists, download details, SHA256SUMS) for the pull-through
 * mirrors. A document is kept in memory for {@code metadata-cache-ttl-seconds} and every fresh copy is also written
 * to storage, so that when the upstream fails (5xx, timeout, unreachable) the last copy seen is served instead:
 * clients keep resolving versions they could resolve before the outage. A 404 is an answer, not a failure, and
 * never falls back.
 */
@Slf4j
@Component
public class UpstreamMetadata {

    static final String PREFIX = "mirror-metadata/";
    private static final long CACHE_MAX_CHARS = 64L * 1024 * 1024;

    private final MirrorDownloadGuard guard;
    private final StorageService storageService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** Weighed by characters: one document may be up to 16 MB, so a count bound could hold gigabytes. */
    private final Cache<URI, String> cache;

    public UpstreamMetadata(MirrorDownloadGuard guard, StorageService storageService, MirrorProperties properties) {
        this.guard = guard;
        this.storageService = storageService;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(properties.getMetadataCacheTtlSeconds()))
                .maximumWeight(CACHE_MAX_CHARS)
                .weigher((URI uri, String body) -> body.length())
                .build();
    }

    /** The document at the URI. Empty when the upstream answers 404. */
    public Optional<String> get(URI uri) {
        String cached = cache.getIfPresent(uri);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<String> body;
        try {
            body = guard.getString(uri);
        } catch (MirrorUpstreamException e) {
            Optional<String> stored = readStored(uri);
            if (stored.isEmpty()) {
                throw e;
            }
            log.warn("Upstream failed for {}, serving the stored copy: {}", uri, e.getMessage());
            // Cached so an outage costs one failed request per TTL, not one per client request.
            cache.put(uri, stored.get());
            return stored;
        }
        body.ifPresent(value -> {
            cache.put(uri, value);
            store(uri, value);
        });
        return body;
    }

    /** Base URL of a service ({@code modules.v1}, {@code providers.v1}) of an upstream, ending in a slash. */
    public URI serviceBase(URI upstream, String service) {
        String discovery = get(upstream.resolve("/.well-known/terraform.json"))
                .orElseThrow(() -> new MirrorUpstreamException("No service discovery on " + upstream.getHost()));
        String path;
        try {
            path = objectMapper.readTree(discovery).path(service).asText("");
        } catch (IOException e) {
            throw new MirrorUpstreamException("Invalid service discovery document on " + upstream.getHost(), e);
        }
        if (path.isBlank()) {
            throw new MirrorUpstreamException(upstream.getHost() + " has no " + service + " service");
        }
        return upstream.resolve(path.endsWith("/") ? path : path + "/");
    }

    static String key(URI uri) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(uri.toString().getBytes(StandardCharsets.UTF_8));
            return PREFIX + uri.getHost() + "/" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Best effort: a storage failure must not fail a request the upstream answered. */
    private void store(URI uri, String body) {
        Path temp = null;
        try {
            temp = Files.createTempFile("mirror-metadata", ".json");
            Files.writeString(temp, body, StandardCharsets.UTF_8);
            storageService.writeObject(key(uri), temp, "application/json");
        } catch (IOException | RuntimeException e) {
            log.warn("Could not store upstream metadata for {}: {}", uri, e.getMessage());
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException e) {
                    log.warn("Could not delete temporary file {}", temp);
                }
            }
        }
    }

    private Optional<String> readStored(URI uri) {
        try {
            return storageService.readObject(key(uri)).map(in -> {
                try (in) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new StorageUnavailableException("Failed to read stored metadata for " + uri, e);
                }
            });
        } catch (RuntimeException e) {
            log.warn("Could not read stored upstream metadata for {}: {}", uri, e.getMessage());
            return Optional.empty();
        }
    }
}
