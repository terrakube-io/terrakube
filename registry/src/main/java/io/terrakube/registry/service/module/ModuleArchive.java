package io.terrakube.registry.service.module;

/**
 * A stored {@code module.zip}.
 *
 * @param downloadUrl the registry URL that serves it
 * @param key         names it in {@code StorageService}, in place of the version
 */
public record ModuleArchive(String downloadUrl, String key) {
}
