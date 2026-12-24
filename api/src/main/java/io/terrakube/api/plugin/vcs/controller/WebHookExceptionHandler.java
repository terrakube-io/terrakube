package io.terrakube.api.plugin.vcs.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Unauthenticated inbound VCS webhook error surface. Always returns empty bodies so callers cannot
 * distinguish missing webhooks, invalid signatures, or internal failures. A body Spring MVC cannot
 * read (not JSON, a media type it does not take) keeps its 4xx status, also without a body.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = WebHookController.class)
public class WebHookExceptionHandler extends ResponseEntityExceptionHandler {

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

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        log.warn("Webhook request refused with status {}", statusCode.value());
        return new ResponseEntity<>(headers, statusCode);
    }
}
