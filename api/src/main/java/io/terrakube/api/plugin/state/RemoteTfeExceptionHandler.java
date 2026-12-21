package io.terrakube.api.plugin.state;

import io.terrakube.api.rs.hooks.workspace.WorkspaceManagementException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Translates exceptions on the Terraform Cloud / Enterprise remote execution surface
 * ({@code /remote/tfe/v2/*}) into the JSON:API error shape expected by the Terraform CLI ({@code go-tfe}).
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = RemoteTfeController.class)
public class RemoteTfeExceptionHandler {

    private static final MediaType JSON_API = MediaType.valueOf("application/vnd.api+json");

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(AccessDeniedException ex) {
        log.warn("Access denied on TFC API: {}", ex.getMessage());
        return jsonApiError(HttpStatus.FORBIDDEN, "forbidden", ex.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("Bad request on TFC API: {}", ex.getMessage());
        return jsonApiError(HttpStatus.BAD_REQUEST, "bad_request", ex.getMessage());
    }

    @ExceptionHandler(WorkspaceManagementException.class)
    public ResponseEntity<Map<String, Object>> handleWorkspaceManagement(WorkspaceManagementException ex) {
        log.warn("Workspace request rejected on TFC API: {}", ex.getMessage());
        HttpStatus status = HttpStatus.valueOf(ex.getStatus());
        String title = status.getReasonPhrase().toLowerCase(Locale.ROOT).replace(' ', '_');
        return jsonApiError(status, title, ex.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> jsonApiError(HttpStatus status, String title, String detail) {
        Map<String, String> error = new HashMap<>();
        error.put("status", String.valueOf(status.value()));
        error.put("title", title);
        error.put("detail", detail);
        Map<String, Object> body = new HashMap<>();
        body.put("errors", List.of(error));
        return ResponseEntity.status(status)
                .contentType(JSON_API)
                .body(body);
    }
}
