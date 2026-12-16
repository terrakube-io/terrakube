package io.terrakube.api.rs.provider.event;

/** What happened to a hosted provider, a signing key, or a documentation set. */
// Lowercase names are the stored values and the JSON:API values the UI and docs use (like JobStatus).
@SuppressWarnings("java:S115")
public enum ProviderPublishAction {
    provider_created,
    provider_deleted,
    version_verified,
    platform_published,
    platform_deleted,
    version_deleted,
    documentation_published,
    documentation_deleted,
    signing_key_added,
    signing_key_deleted
}
