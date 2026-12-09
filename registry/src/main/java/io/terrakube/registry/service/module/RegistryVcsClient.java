package io.terrakube.registry.service.module;

import feign.Param;
import feign.RequestLine;

/**
 * Lightweight Feign client for fetching VCS connection attributes including {@code endpoint} and
 * {@code apiUrl} (omitted from {@code io.terrakube.client.model.organization.vcs.VcsAttributes}).
 */
public interface RegistryVcsClient {

    @RequestLine("GET /api/v1/organization/{organizationId}/vcs/{vcsId}")
    VcsResponse getVcsById(@Param("organizationId") String organizationId, @Param("vcsId") String vcsId);

    record VcsResponse(VcsData data) {
    }

    record VcsData(String id, String type, VcsAttributes attributes) {
    }

    record VcsAttributes(
            String name,
            String description,
            String clientId,
            String accessToken,
            String vcsType,
            String connectionType,
            String endpoint,
            String apiUrl) {
    }
}
