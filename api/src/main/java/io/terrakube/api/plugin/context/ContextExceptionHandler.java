package io.terrakube.api.plugin.context;

import com.fasterxml.jackson.core.JacksonException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

/**
 * Centralised exception mapping for the {@code /context/v1} surface, preserving the controlled
 * {@code 503 UNAVAILABLE} payload (with {@code Retry-After}) and {@code 400}/{@code 404}/{@code 409}
 * contracts expected by the executor, runners, and UI.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = ContextController.class)
public class ContextExceptionHandler {

    private final ContextProperties contextProperties;

    public ContextExceptionHandler(ContextProperties contextProperties) {
        this.contextProperties = contextProperties;
    }

    @ExceptionHandler({JacksonException.class, InvalidContextPatchException.class, ContextController.InvalidContextPayloadException.class})
    public ResponseEntity<String> handleBadPayload(Exception e) {
        log.warn("Invalid context payload or patch: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{}");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<String> handleResponseStatus(ResponseStatusException e, HttpServletRequest request) {
        if (request != null && request.getRequestURI() != null && request.getRequestURI().endsWith("/stream")) {
            return ResponseEntity.status(e.getStatusCode()).build();
        }
        return ResponseEntity.status(e.getStatusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{}");
    }

    @ExceptionHandler({IOException.class, RuntimeException.class})
    public ResponseEntity<String> handleUnavailable(Exception e) {
        log.warn("Controlled context failure: {}", e.getMessage());
        int retryAfter = contextProperties.getRetryAfterSeconds();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"structuredOutputStatus\":{\"state\":\"UNAVAILABLE\"},\"retryAfterSeconds\":" + retryAfter + "}");
    }
}
