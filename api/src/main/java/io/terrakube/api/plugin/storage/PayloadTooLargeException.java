package io.terrakube.api.plugin.storage;

/**
 * Thrown when a streaming upload exceeds its configured maximum allowed byte size.
 */
public class PayloadTooLargeException extends RuntimeException {

    public PayloadTooLargeException(String message) {
        super(message);
    }
}
