package io.terrakube.api.plugin.migrate;

import org.springframework.http.HttpStatus;

public class MigrationValidationException extends RuntimeException {
    private final HttpStatus status;

    public MigrationValidationException(String message, Throwable cause) {
        this(message, cause, HttpStatus.BAD_REQUEST);
    }

    public MigrationValidationException(String message, Throwable cause, HttpStatus status) {
        super(message, cause);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
