package io.terrakube.registry.service.cache;

import feign.Param;
import feign.RequestLine;

import java.util.List;
import java.util.UUID;

/** A read-only cursor per registry replica. The API owns the shared feed and its Redis credentials. */
public interface RegistryChangeClient {

    @RequestLine("GET /internal/v1/registry-changes?after={after}")
    Page changes(@Param("after") UUID after);

    record Change(String kind, String organization, String name, String provider) {}
    record Page(UUID cursor, Boolean reset, List<Change> changes) {}
}
