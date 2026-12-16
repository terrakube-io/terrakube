package io.terrakube.api.plugin.vcs.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Unauthenticated inbound VCS webhook error surface. Always returns empty bodies so callers cannot
 * distinguish missing webhooks, invalid signatures, or internal failures.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = WebHookController.class)
public class WebHookExceptionHandler {

    @ExceptionHandler({IllegalArgumentException.class, SecurityException.class})
    public ResponseEntity<Void> handleRejected(RuntimeException e) {
        log.warn("Webhook request rejected");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> handleFailure(Exception e) {
        log.error("Error processing webhook", e);
        return ResponseEntity.internalServerError().build();
    }
}
