package io.terrakube.executor.configuration.security;

import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Authenticates persistent executor dispatch requests ({@code POST /api/v1/terraform-rs})
 * via single-use {@code tkb_...} bootstrap tokens claimed from the Terrakube API.
 * <p>
 * Capacity is checked <em>before</em> claiming so a busy pod returns {@code 503} without
 * consuming the single-use bootstrap token.
 */
@Slf4j
@RequiredArgsConstructor
public class BootstrapClaimAuthenticationFilter extends OncePerRequestFilter {

    public static final String CLAIMED_JOB_ATTR = "terrakube.bootstrap.claimedJob";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^tkb_[A-Za-z0-9_-]{36,124}$");

    private final ExecutorClaimClient executorClaimClient;
    private final ExecutorCapacityGate executorCapacityGate;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        return path == null || (!path.equals("/api/v1/terraform-rs") && !path.startsWith("/api/v1/terraform-rs/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing bootstrap bearer token");
            return;
        }
        String token = authHeader.substring(BEARER_PREFIX.length()).trim();
        if (!TOKEN_PATTERN.matcher(token).matches()) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid bootstrap token format");
            return;
        }

        if (executorCapacityGate != null && executorCapacityGate.isBusy()) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Executor is busy");
            return;
        }

        TerraformJob claimedJob;
        try {
            claimedJob = executorClaimClient.claim(token);
        } catch (ExecutorClaimClient.BootstrapClaimUnauthorizedException e) {
            log.warn("Rejected dispatch with invalid or replayed bootstrap token: {}", e.getMessage());
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid or already consumed bootstrap token");
            return;
        } catch (ExecutorClaimClient.BootstrapClaimException e) {
            log.warn("Bootstrap claim failed transiently: {}", e.getMessage());
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Bootstrap claim unavailable");
            return;
        }

        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                "bootstrap-dispatcher",
                null,
                List.of(new SimpleGrantedAuthority(ExecutorManagerResolver.ROLE_API_DISPATCHER)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        request.setAttribute(CLAIMED_JOB_ATTR, claimedJob);
        filterChain.doFilter(request, response);
    }

    private static void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(message);
    }
}
