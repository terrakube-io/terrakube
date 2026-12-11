package io.terrakube.api.rs.hooks.vcs;

import com.yahoo.elide.core.exceptions.HttpStatusException;

public class VcsCallbackException extends HttpStatusException {
    public VcsCallbackException(int status, String message) {
        super(status, message);
    }
}
