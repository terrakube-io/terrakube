package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.core.exceptions.HttpStatusException;

/** A provider, signing key, or documentation change refused by a hook, with the status and message to return. */
public class ProviderManagementException extends HttpStatusException {
    public ProviderManagementException(int status, String message) {
        super(status, message);
    }
}
