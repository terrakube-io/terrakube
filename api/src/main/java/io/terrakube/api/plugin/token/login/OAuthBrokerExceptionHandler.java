package io.terrakube.api.plugin.token.login;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * Translates CLI login broker exceptions into RFC 6749 JSON errors for {@code /oauth/token} and
 * rendered HTML error pages for the browser-facing {@code /oauth/*} endpoints.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = OAuthBrokerController.class)
@RequiredArgsConstructor
public class OAuthBrokerExceptionHandler {

    private final ConsentPageRenderer consentPageRenderer;

    @ExceptionHandler(BrokerBadRequestException.class)
    public ResponseEntity<Object> handleBadRequest(BrokerBadRequestException e, HttpServletRequest request) {
        if (isTokenEndpoint(request)) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "invalid_grant"));
        }
        return ResponseEntity.badRequest()
                .contentType(MediaType.TEXT_HTML)
                .body(consentPageRenderer.renderError(e.getMessage()));
    }

    @ExceptionHandler(BrokerUpstreamException.class)
    public ResponseEntity<Object> handleUpstream(BrokerUpstreamException e, HttpServletRequest request) {
        if (isTokenEndpoint(request)) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "server_error"));
        }
        return ResponseEntity.badRequest()
                .contentType(MediaType.TEXT_HTML)
                .body(consentPageRenderer.renderError(e.getMessage()));
    }

    private static boolean isTokenEndpoint(HttpServletRequest request) {
        return request != null && request.getRequestURI() != null && request.getRequestURI().endsWith("/token");
    }
}
