package io.terrakube.api.plugin.binary;

/**
 * Thrown when a job exceeds the allowed number of binary cache misses.
 */
public class BinaryCacheRateLimitException extends RuntimeException {

    public BinaryCacheRateLimitException(String message) {
        super(message);
    }
}
