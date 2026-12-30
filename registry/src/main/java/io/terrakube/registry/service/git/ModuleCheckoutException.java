package io.terrakube.registry.service.git;

/** The Git checkout failed before the module was packaged or handed to storage. */
public final class ModuleCheckoutException extends RuntimeException {
    public ModuleCheckoutException(Throwable cause) {
        super("Failed to clone the requested module tag", cause);
    }
}
