package io.terrakube.registry.service.module;

import java.util.List;
import java.util.UUID;

import feign.Param;
import feign.RequestLine;

/**
 * Lightweight Feign client for fetching VCS connection attributes including {@code endpoint} and
 * {@code apiUrl} (omitted from {@code io.terrakube.client.model.organization.vcs.VcsAttributes}).
 */
public interface RegistryVcsClient {

    @RequestLine("GET /api/v1/organization/{organizationId}/vcs/{vcsId}")
    VcsResponse getVcsById(@Param("organizationId") String organizationId, @Param("vcsId") String vcsId);

    @RequestLine("GET /api/v1/github_app_token?filter[github_app_token]=vcsId=={vcsId};appId=={appId};owner=={owner}")
    AppTokens getAppTokens(@Param("vcsId") UUID vcsId, @Param("appId") String appId, @Param("owner") String owner);

    record AppTokens(List<AppToken> data) {
    }

    record AppToken(AppTokenAttributes attributes) {
    }

    record AppTokenAttributes(UUID vcsId, String appId, String owner, String token) {
        @Override
        public String toString() {
            return "AppTokenAttributes[redacted]";
        }
    }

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
