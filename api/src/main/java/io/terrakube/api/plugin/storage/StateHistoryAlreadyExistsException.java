package io.terrakube.api.plugin.storage;

/**
 * Thrown when attempting to overwrite an immutable historical state snapshot.
 */
public class StateHistoryAlreadyExistsException extends RuntimeException {

    public StateHistoryAlreadyExistsException(String message) {
        super(message);
    }
}
