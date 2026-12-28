package io.terrakube.api.plugin.mcp;

import com.nimbusds.jose.JOSEException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.text.ParseException;
import java.util.List;

import static io.terrakube.api.plugin.mcp.McpOAuthController.RESOURCE_METADATA;
import static io.terrakube.api.plugin.mcp.McpOAuthController.SERVER_METADATA;

@Configuration(proxyBeanMethods = false)
class McpSecurity {
    @Bean
    @Order(-1)
    SecurityFilterChain mcpChain(HttpSecurity http, ObjectProvider<McpGrants> provider) {
        var grants = provider.getIfAvailable();
        // RFC 9728 and RFC 8414 insert the discovery prefix before the entire resource path.
        URI resource = grants == null ? null : URI.create(grants.resource);
        try {
            return http.securityMatcher("/mcp", "/mcp-oauth/**",
                    RESOURCE_METADATA + "/mcp", RESOURCE_METADATA + "/api/mcp",
                    SERVER_METADATA + "/mcp", SERVER_METADATA + "/api/mcp")
                // Bearer and token requests do not use browser authentication. Browser consent
                // checks the Origin and a one-time, cookie-bound CSRF token in McpOAuthController.
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(requestFilter(grants, resource), AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.requestMatchers("/mcp").authenticated().anyRequest().permitAll()).build();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot configure MCP security", e);
        }
    }

    OncePerRequestFilter requestFilter(McpGrants grants, URI resource) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                String path = req.getServletPath();
                if (grants == null || (path.startsWith("/.well-known/")
                        && !path.equals(RESOURCE_METADATA + resource.getPath())
                        && !path.equals(SERVER_METADATA + resource.getPath()))) {
                    res.setStatus(404);
                    return;
                }

                String origin = req.getHeader("Origin");
                boolean mcp = "/mcp".equals(path);
                if (!resource.getAuthority().equalsIgnoreCase(req.getHeader("Host"))
                        || (mcp && origin != null && !origin.equals("https://" + resource.getAuthority()))) {
                    res.setStatus(403);
                    return;
                }
                res.setHeader("Cache-Control","no-store");
                res.setHeader("Referrer-Policy","no-referrer");
                if (mcp && !authenticate(req, res, grants, resource)) return;
                chain.doFilter(req,res);
            }
        };
    }

    private static boolean authenticate(HttpServletRequest req, HttpServletResponse res,
                                        McpGrants grants, URI resource) {
        try {
            String header = req.getHeader("Authorization");
            if (header == null || !header.startsWith("Bearer ")) throw new SecurityException();
            var jwt = grants.verify(header.substring(7));
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
            return true;
        } catch (DataAccessException failure) {
            res.setStatus(McpGrants.unavailable(failure)
                    ? HttpServletResponse.SC_SERVICE_UNAVAILABLE : HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        } catch (ParseException | SecurityException | IllegalArgumentException _) {
            res.setHeader("WWW-Authenticate", "Bearer resource_metadata=\"" + resource.resolve(RESOURCE_METADATA + resource.getPath())
                    + "\", scope=\"mcp:read\"");
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        } catch (JOSEException | RuntimeException _) {
            res.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
        return false;
    }
}
