package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

@Configuration
public class PullSecurity {
    // Authentication is per request in PullIdentity. The CSRF cookie grants no runner authority.
    @Bean
    @Order(-20)
    SecurityFilterChain pullChain(HttpSecurity http) {
        // Keep the CSRF check independent of API replica affinity and the runner proof.
        var csrf = new CookieCsrfTokenRepository();
        csrf.setCookieName("__Host-terrakube-pull");
        csrf.setCookieCustomizer(cookie -> cookie.path("/").httpOnly(true).secure(true).sameSite("Strict"));
        return http.securityMatcher("/executor/v1/**")
                .csrf(config -> config.csrfTokenRepository(csrf))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.requestMatchers(HttpMethod.GET, "/executor/v1/csrf", "/executor/v1/demand").permitAll()
                        .requestMatchers(HttpMethod.POST,
                        "/executor/v1/register","/executor/v1/work/request","/executor/v1/work/claim",
                        "/executor/v1/work/heartbeat","/executor/v1/work/complete").permitAll()
                        .anyRequest().denyAll()).build();
    }
}
