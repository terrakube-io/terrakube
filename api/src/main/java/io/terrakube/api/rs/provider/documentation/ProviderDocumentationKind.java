package io.terrakube.api.rs.provider.documentation;

/** The kinds of pages in the standard provider documentation layout, in navigation order. */
// Lowercase names are the stored values and the JSON:API values the UI and docs use (like JobStatus).
@SuppressWarnings("java:S115")
public enum ProviderDocumentationKind {
    overview,
    resource,
    data_source,
    ephemeral_resource,
    list_resource,
    action,
    function,
    guide
}
