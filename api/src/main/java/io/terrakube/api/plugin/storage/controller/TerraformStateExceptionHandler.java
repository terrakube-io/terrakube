package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.logs.StepLogUnavailableException;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.plugin.streaming.SseCapacityExceededException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Centralised error handling for the Terraform state backend and step-output endpoints
 * ({@code /tfstate/v1/**}, {@code /tfoutput/v1/**}). Spring MVC's own exceptions (a missing
 * parameter, a stream that timed out or whose client left) keep their status through
 * {@link ResponseEntityExceptionHandler} instead of reaching the catch-all.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {TerraformStateController.class, TerraformOutputController.class})
public class TerraformStateExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(TerraformStateController.PayloadTooLargeException.class)
    public ResponseEntity<Void> handlePayloadTooLarge(TerraformStateController.PayloadTooLargeException e) {
        log.warn("HTTP backend state upload payload exceeded maximum size: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
    }

    @ExceptionHandler(SseCapacityExceededException.class)
    public ResponseEntity<Void> handleSseCapacityExceeded() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .build();
    }

    @ExceptionHandler(StepLogUnavailableException.class)
    public ResponseEntity<Void> handleStepLogUnavailable(StepLogUnavailableException e) {
        log.warn("Archived step log temporarily unavailable: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .build();
    }

    // Repeats StorageExceptionHandler: the catch-all below would otherwise answer first, with a 500.
    @ExceptionHandler(StorageUnavailableException.class)
    public ResponseEntity<Void> handleStorageUnavailable(StorageUnavailableException e) {
        log.warn("Storage temporarily unavailable: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> handleResponseStatus(ResponseStatusException e, HttpServletRequest request) {
        // An EventSource accepts text/event-stream only and reads nothing but the status.
        if (request.getRequestURI().endsWith("/stream")) {
            return ResponseEntity.status(e.getStatusCode()).build();
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(e.getStatusCode(), e.getReason());
        return ResponseEntity.status(e.getStatusCode()).body(problem);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception e) throws Exception {
        if (e instanceof AccessDeniedException || e instanceof AuthenticationException) {
            throw e;
        }
        log.error("Error during state operation: {}", e.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "State operation failed");
        problem.setTitle("State operation failed");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(problem);
    }
}
