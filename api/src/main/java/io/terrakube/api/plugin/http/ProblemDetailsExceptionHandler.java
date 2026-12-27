package io.terrakube.api.plugin.http;

import org.springframework.core.annotation.Order;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * RFC 9457 {@code ProblemDetail} responses for Spring MVC's own exceptions (a missing parameter, an
 * unreadable body) on every controller that has no handler of its own, and for the requests that
 * are refused before a controller is chosen (405, 415) on all of them.
 *
 * <p>This is what {@code spring.mvc.problemdetails.enabled=true} would register. Spring Boot leaves
 * its handler out as soon as the application has a {@link ResponseEntityExceptionHandler} bean, and
 * the handlers of the single surfaces are such beans, so the property would do nothing here.
 */
@Order(0)
@RestControllerAdvice
public class ProblemDetailsExceptionHandler extends ResponseEntityExceptionHandler {
}
