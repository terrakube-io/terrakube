package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.core.exceptions.HttpStatusException;
import org.apache.hc.core5.http.HttpStatus;

public class AgentReferenceException extends HttpStatusException {
    public AgentReferenceException(String message) {
        super(HttpStatus.SC_CONFLICT, message);
    }
}
