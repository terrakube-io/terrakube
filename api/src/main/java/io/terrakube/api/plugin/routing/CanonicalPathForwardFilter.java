package io.terrakube.api.plugin.routing;

import java.io.IOException;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Serves every legacy API path under the canonical {@code /api} prefix used on a single-domain
 * host: {@code /api/<legacy>} is forwarded to {@code /<legacy>}. Elide's {@code /api/v1} is already
 * canonical and passes through.
 *
 * <p>The filter runs before Spring Security, so the security chain only ever evaluates the legacy
 * path on the FORWARD dispatch and authorization is identical for both spellings. Because it also
 * runs before Spring Security's request firewall, it rejects suspicious raw paths itself.
 *
 * <p>Registered only in single-domain mode (TerrakubePublicUrl set), so split-domain installs do
 * not grow a second spelling of every path that ingress or WAF rules would not match.
 *
 * <p>A near-identical copy lives in registry/src/main/java/io/terrakube/registry/routing/CanonicalPathForwardFilter.java; keep the two in step.
 */
public class CanonicalPathForwardFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api";
    private static final String[] REJECTED = {";", "%2e", "%2f", "%5c", "\\", "/..", "//"};

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String raw = request.getRequestURI().substring(request.getContextPath().length());
        if (!raw.startsWith(PREFIX + "/")) {
            chain.doFilter(request, response);
            return;
        }
        if (isSuspicious(raw)) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        String path = servletPath(request);
        if (path.equals("/api/v1") || path.startsWith("/api/v1/")) {
            chain.doFilter(request, response);
            return;
        }
        if (path.equals("/api/actuator") || path.startsWith("/api/actuator/")) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        request.getRequestDispatcher(raw.substring(PREFIX.length())).forward(request, response);
    }

    static boolean isSuspicious(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        for (String token : REJECTED) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static String servletPath(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }

    @Configuration
    @ConditionalOnExpression("!'${io.terrakube.public-url:}'.isBlank()")
    static class Registration {
        @Bean
        FilterRegistrationBean<CanonicalPathForwardFilter> canonicalPathForwardFilter() {
            FilterRegistrationBean<CanonicalPathForwardFilter> bean =
                    new FilterRegistrationBean<>(new CanonicalPathForwardFilter());
            // Leave the absolute highest order to pre-dispatch request guards, including the
            // webhook body cap that must run before this filter forwards /api/webhook aliases.
            bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
            bean.setDispatcherTypes(DispatcherType.REQUEST);
            // No URL pattern: the container matches patterns on the normalized path, which would let
            // raw paths such as /api/..;/actuator bypass the checks above.
            return bean;
        }
    }
}
