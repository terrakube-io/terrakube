package io.terrakube.api.rs.hooks.agent;

import com.yahoo.elide.core.exceptions.HttpStatusException;
import org.springframework.http.HttpStatus;

public class AgentReferenceException extends HttpStatusException {
    public AgentReferenceException(String message) {
        super(HttpStatus.CONFLICT.value(), message);
    }
}
