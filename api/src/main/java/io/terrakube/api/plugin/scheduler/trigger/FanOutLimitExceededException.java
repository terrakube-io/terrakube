package io.terrakube.api.plugin.scheduler.trigger;

import com.yahoo.elide.core.exceptions.HttpStatusException;
import org.springframework.http.HttpStatus;

/**
 * Raised when creating a run trigger would push a source workspace's enabled outbound edge
 * count past {@code io.terrakube.run-trigger.max-outbound-triggers-per-workspace}. Answered as 400: the
 * request is well formed, there are just too many of them already.
 */
public class FanOutLimitExceededException extends HttpStatusException {

    public FanOutLimitExceededException(String message) {
        super(HttpStatus.BAD_REQUEST.value(), message);
    }
}
