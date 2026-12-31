package io.terrakube.executor.configuration.security;

import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Slf4j
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true, securedEnabled = true, jsr250Enabled = true)
public class SecurityAdapter {

    @Bean
    @Order(1)
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            @Autowired(required = false) InternalSecretLoader secretLoader,
            @Autowired(required = false) ExecutorClaimClient executorClaimClient,
            @Autowired(required = false) ExecutorCapacityGate executorCapacityGate,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled,
            @Value("${io.terrakube.executor.flags.ephemeral:false}") boolean ephemeral) throws Exception {
        if (bootstrapAuthEnabled) {
            http.cors(Customizer.withDefaults())
                    .csrf(csrf -> csrf.ignoringRequestMatchers("/api/v1/terraform-rs/**"));
            if (ephemeral || "worker".equals(System.getenv("ExecutorPullRole"))) {
                http.authorizeHttpRequests(authz -> authz
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/**").permitAll()
                        .requestMatchers("/api/v1/terraform-rs/**").denyAll()
                        .anyRequest().denyAll());
                return http.build();
            }
            if (executorClaimClient == null) {
                throw new IllegalStateException(
                        "ExecutorClaimClient is required when io.terrakube.executor.bootstrap-auth.enabled=true");
            }
            BootstrapClaimAuthenticationFilter bootstrapFilter =
                    new BootstrapClaimAuthenticationFilter(executorClaimClient, executorCapacityGate);
            http.addFilterBefore(bootstrapFilter, UsernamePasswordAuthenticationFilter.class)
                    .authorizeHttpRequests(authz -> authz
                            .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                            .requestMatchers("/actuator/**").permitAll()
                            .requestMatchers("/api/v1/terraform-rs/**")
                            .hasAuthority(ExecutorManagerResolver.ROLE_API_DISPATCHER)
                            .anyRequest().authenticated());
            return http.build();
        }

        final String effectiveSecret = secretLoader != null ? secretLoader.getInternalSecret() : "";
        http.cors(Customizer.withDefaults())
                .authorizeHttpRequests(authz -> {
                    authz.requestMatchers("/actuator/**").permitAll()
                            .requestMatchers("/api/v1/terraform-rs/**")
                            .hasAuthority(ExecutorManagerResolver.ROLE_API_DISPATCHER)
                            .anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> {
                    AuthenticationManagerResolver<HttpServletRequest> authenticationManagerResolver = ExecutorManagerResolver
                            .builder()
                            .internalJwtSecret(effectiveSecret)
                            .build();
                    oauth2.authenticationManagerResolver(authenticationManagerResolver);
                });

        return http.build();
    }
}
