package io.terrakube.api.plugin.token.dynamic;

/**
 * Credential preparation for a job failed. The message is safe to show to the user and to store on
 * the job: it never contains tokens, request or response bodies.
 */
public class DynamicCredentialsException extends RuntimeException {
    private final boolean retryable;

    public DynamicCredentialsException(String message) {
        this(message, null);
    }

    public DynamicCredentialsException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public DynamicCredentialsException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
