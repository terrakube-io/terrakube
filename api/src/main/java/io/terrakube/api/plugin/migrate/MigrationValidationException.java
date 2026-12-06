package io.terrakube.api.plugin.migrate;

public class MigrationValidationException extends RuntimeException {
    public MigrationValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
