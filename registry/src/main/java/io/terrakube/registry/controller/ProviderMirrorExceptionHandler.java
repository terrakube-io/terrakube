package io.terrakube.registry.controller;

import io.terrakube.registry.service.mirror.MirrorBusyException;
import io.terrakube.registry.service.mirror.MirrorUpstreamException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates provider network mirror errors into the bodyless status codes and {@code Retry-After}
 * header expected by the Terraform CLI.
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = ProviderMirrorWebServiceImpl.class)
public class ProviderMirrorExceptionHandler {

    @ExceptionHandler(MirrorUpstreamException.class)
    public ResponseEntity<Void> handleMirrorUpstream(MirrorUpstreamException e) {
        log.warn("Provider mirror upstream failure: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }

    @ExceptionHandler(MirrorBusyException.class)
    public ResponseEntity<Void> handleMirrorBusy(MirrorBusyException e) {
        log.warn("Provider mirror busy: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "10")
                .build();
    }
}
