package io.terrakube.api.plugin.provider.publish;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Renders refused publish requests in the JSON:API error shape the UI already reads (docs/ops/registry-provider-publishing.md). */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = ProviderPublishController.class)
public class ProviderPublishExceptionHandler {

    @ExceptionHandler(ProviderPublishException.class)
    public ResponseEntity<Map<String, Object>> handle(ProviderPublishException exception) {
        if (exception.getStatus().is5xxServerError()) {
            log.error("Provider publish failed: {}", exception.getMessage(), exception.getCause());
        } else {
            log.info("Provider publish refused ({}): {}", exception.getCode(), exception.getMessage());
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("status", String.valueOf(exception.getStatus().value()));
        error.put("code", exception.getCode());
        error.put("detail", exception.getMessage());
        if (exception.getFile() != null) {
            error.put("meta", Map.of("file", exception.getFile()));
        }
        ResponseEntity.BodyBuilder response = ResponseEntity.status(exception.getStatus())
                .contentType(MediaType.APPLICATION_JSON);
        if (exception.getRetryAfterSeconds() != null) {
            response.header(HttpHeaders.RETRY_AFTER, String.valueOf(exception.getRetryAfterSeconds()));
        }
        return response.body(Map.of("errors", List.of(error)));
    }
}
