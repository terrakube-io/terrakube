package io.terrakube.api.plugin.storage.model;

import java.time.Instant;
import java.util.Map;

public record PresignedUrl(String url, String method, Map<String, String> headers, Instant expiresAt) {

    public PresignedUrl {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }
}
