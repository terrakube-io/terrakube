package io.terrakube.api.rs.hooks.policy;

import com.yahoo.elide.core.exceptions.HttpStatusException;

public class PolicySetManagementException extends HttpStatusException {
    public PolicySetManagementException(int status, String message) {
        super(status, message);
    }
}
