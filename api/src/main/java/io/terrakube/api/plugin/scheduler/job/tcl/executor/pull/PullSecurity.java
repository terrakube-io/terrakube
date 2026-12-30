package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class PullSecurity {
    // Authentication is per request in PullIdentity. No browser cookies or general API bearers here.
    @Bean
    @Order(-20)
    SecurityFilterChain pullChain(HttpSecurity http) {
        return http.securityMatcher("/executor/v1/**")
                // Exempt only requests bearing an explicit non-cookie credential. Browser
                // forms cannot set either header, and every controller verifies its credential.
                .csrf(c -> c.ignoringRequestMatchers(request -> request.getHeader("X-Proof") != null
                        || request.getHeader("X-Enrollment") != null))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.requestMatchers(HttpMethod.GET, "/executor/v1/demand").permitAll()
                        .requestMatchers(HttpMethod.POST,
                        "/executor/v1/register","/executor/v1/work/request","/executor/v1/work/claim",
                        "/executor/v1/work/heartbeat","/executor/v1/work/complete").permitAll()
                        .anyRequest().denyAll()).build();
    }
}
