package io.terrakube.api.plugin.provider.publish;

import lombok.Getter;

/** A submitted signing key that cannot be registered, with a reason a person can act on. */
@Getter
public class SigningKeyException extends Exception {

    public enum Reason {
        EMPTY,
        TOO_LARGE,
        PRIVATE_KEY,
        NOT_A_PUBLIC_KEY,
        MULTIPLE_KEYS,
        UNSUPPORTED_ALGORITHM,
        REVOKED
    }

    private final Reason reason;

    public SigningKeyException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
