package io.terrakube.registry.service.git;

/**
 * Thrown when a module's configured source URL, folder path, or cloned repository contents
 * fail security validation (untrusted VCS host, path traversal, or symbolic links).
 */
public class InvalidModuleSourceException extends IllegalArgumentException {

    public InvalidModuleSourceException(String message) {
        super(message);
    }
}
