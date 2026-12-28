package io.terrakube.api.plugin.http;

import io.terrakube.api.plugin.importer.tfcloud.controller.TfCloudController;
import io.terrakube.api.plugin.migrate.MigrateController;
import io.terrakube.api.plugin.migrate.MigrationValidationException;
import io.terrakube.api.plugin.notification.controller.NotificationTestController;
import io.terrakube.api.plugin.notification.sender.NotificationDeliveryException;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.plugin.vcs.controller.VcsRepositoryController;
import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.vcs.discovery.VcsDiscoveryNotSupportedException;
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
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;

/**
 * Centralised RFC 9457 {@link ProblemDetail} exception handling for Terrakube's own UI/API
 * controllers, kept separate from Elide, TFE, OAuth2, and inbound webhook protocol surfaces.
 * Spring MVC's own exceptions (a missing parameter, an unreadable body) keep their status through
 * {@link ResponseEntityExceptionHandler} instead of reaching the catch-all. In the application
 * {@link ProblemDetailsExceptionHandler} comes first and answers them the same way.
 */
@Slf4j
@Order(Ordered.LOWEST_PRECEDENCE - 20)
@RestControllerAdvice(assignableTypes = {
        VcsRepositoryController.class,
        TfCloudController.class,
        NotificationTestController.class,
        MigrateController.class
})
public class TerrakubeApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final String RATE_LIMIT_MESSAGE =
            "Terraform Cloud API rate limit exceeded. Please wait a moment and try again.";

    @ExceptionHandler(OAuthUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleOAuthUnavailable(OAuthUnavailableException e) {
        HttpStatus status = e.requiresReconnect() ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.SERVICE_UNAVAILABLE;
        var response = ResponseEntity.status(status);
        if (status == HttpStatus.SERVICE_UNAVAILABLE) response.header(HttpHeaders.RETRY_AFTER, "15");
        return response.body(ProblemDetail.forStatusAndDetail(status, e.getMessage()));
    }

    @ExceptionHandler(VcsDiscoveryNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleVcsDiscoveryNotSupported(VcsDiscoveryNotSupportedException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        problem.setTitle("VCS discovery not supported");
        return ResponseEntity.unprocessableEntity().body(problem);
    }

    @ExceptionHandler(HttpClientErrorException.TooManyRequests.class)
    public ResponseEntity<ProblemDetail> handleTooManyRequests(HttpClientErrorException.TooManyRequests e) {
        HttpHeaders headers = new HttpHeaders();
        HttpHeaders responseHeaders = e.getResponseHeaders();
        if (responseHeaders != null) {
            String retryAfter = responseHeaders.getFirst(HttpHeaders.RETRY_AFTER);
            if (retryAfter != null && !retryAfter.isBlank()) {
                headers.set(HttpHeaders.RETRY_AFTER, retryAfter);
            }
        }
        log.warn("Terraform Cloud importer request hit a rate limit: {}", e.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_MESSAGE);
        problem.setTitle("Upstream rate limit exceeded");
        return new ResponseEntity<>(problem, headers, HttpStatus.TOO_MANY_REQUESTS);
    }

    @ExceptionHandler(NotificationDeliveryException.class)
    public ResponseEntity<ProblemDetail> handleNotificationDelivery(NotificationDeliveryException e) {
        log.warn("Notification delivery failed: {}", e.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_GATEWAY, "Notification delivery failed");
        problem.setTitle("Notification delivery failed");
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(problem);
    }

    // The migration endpoint answers {"status": ..., "message": ...} on success and on failure alike.
    // A ProblemDetail cannot carry it: its own "status" member is the HTTP status.
    @ExceptionHandler(MigrationValidationException.class)
    public ResponseEntity<Map<String, String>> handleMigrationValidation(MigrationValidationException e) {
        log.warn("Workspace migration rejected: {}", e.getMessage());
        String guidance = e.getStatus() == HttpStatus.CONFLICT
                ? "Wait for active runs to finish and retry."
                : "Resolve the issue and retry.";
        return ResponseEntity.status(e.getStatus())
                .body(Map.of(
                        "status", "error",
                        "message", "Migration failed: " + e.getMessage() + ". " + guidance));
    }

    // Repeats StorageExceptionHandler: the catch-all below would otherwise answer first, with a 500.
    @ExceptionHandler(StorageUnavailableException.class)
    public ResponseEntity<Void> handleStorageUnavailable(StorageUnavailableException e) {
        log.warn("Storage temporarily unavailable: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception e) throws Exception {
        if (e instanceof AccessDeniedException || e instanceof AuthenticationException) {
            throw e;
        }
        log.error("Unexpected API error: {}", e.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred");
        problem.setTitle("Internal server error");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(problem);
    }
}
