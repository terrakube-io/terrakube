package io.terrakube.api.plugin.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.List;

@Configuration(proxyBeanMethods = false)
class McpSecurity {
    @Bean
    @Order(-1)
    SecurityFilterChain mcpChain(HttpSecurity http, ObjectProvider<McpGrants> provider) throws Exception {
        var grants = provider.getIfAvailable();
        return http.securityMatcher("/mcp","/mcp-oauth/**","/.well-known/oauth-protected-resource/mcp",
                "/.well-known/oauth-authorization-server/mcp")
            .csrf(c -> c.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .addFilterBefore(new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    if (grants == null) {
                        res.setStatus(404);
                        return;
                    }
                    URI base = URI.create(grants.base);
                    String origin = req.getHeader("Origin");
                    boolean mcp = "/mcp".equals(req.getServletPath());
                    if (!base.getAuthority().equalsIgnoreCase(req.getHeader("Host"))
                            || (mcp && origin != null && !origin.equals("https://" + base.getAuthority()))) {
                        res.setStatus(403);
                        return;
                    }
                    res.setHeader("Cache-Control","no-store");
                    res.setHeader("Referrer-Policy","no-referrer");
                    if (mcp) {
                        try {
                            String header = req.getHeader("Authorization");
                            if (header == null || !header.startsWith("Bearer ")) throw new SecurityException();
                            var jwt = grants.verify(header.substring(7));
                            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,List.of()));
                        } catch (Exception invalid) {
                            res.setHeader("WWW-Authenticate","Bearer resource_metadata=\"" + grants.base
                                + "/.well-known/oauth-protected-resource/mcp\", scope=\"mcp:read\"");
                            res.setStatus(401);
                            return;
                        }
                    }
                    chain.doFilter(req,res);
                }
            }, AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(a -> a.requestMatchers("/mcp").authenticated().anyRequest().permitAll()).build();
    }
}
