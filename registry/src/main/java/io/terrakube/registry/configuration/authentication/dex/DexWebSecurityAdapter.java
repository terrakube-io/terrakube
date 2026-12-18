package io.terrakube.registry.configuration.authentication.dex;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.service.token.TokenStatusClient;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "io.terrakube.registry.authentication", name = "type", havingValue = "DEX")
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true, securedEnabled = true, jsr250Enabled = true)
public class DexWebSecurityAdapter {


    @Bean
    @Order(0)
    public SecurityFilterChain filterChainTerraformLogin(HttpSecurity http) throws Exception {
        return http.securityMatchers(
                        requestMatcherConfigurer ->
                                requestMatcherConfigurer
                                        .requestMatchers(HttpMethod.GET, "/.well-known/**")
                ).authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           RegistryTokenProperties tokenProperties,
                                           @Value("${io.terrakube.registry.authentication.type:DEX}") String authType,
                                           TerrakubeClient terrakubeClient,
                                           TokenStatusClient tokenStatusClient,
                                           OpenRegistryProperties openRegistryProperties,
                                           ObjectMapper objectMapper) throws Exception {
        tokenProperties.requireSecrets();
        String issuerUri = tokenProperties.getIssuerUri();
        if (issuerUri == null || issuerUri.isBlank()) {
            throw new IllegalStateException("io.terrakube.token.issuer-uri (DexIssuerUri) must be configured when io.terrakube.registry.authentication.type=" + authType);
        }
        http.cors(Customizer.withDefaults())
                .authorizeHttpRequests(authz -> authz
                        .requestMatchers("/.well-known/**").permitAll()
                        .requestMatchers("/actuator/**").permitAll()
                        .requestMatchers("/terraform/modules/v1/download/**").permitAll()
                        // Mirror archives only; the controller requires a ticket or an authorized token.
                        .requestMatchers(HttpMethod.GET, "/terraform/providers/mirror/v1/*/*/*/*/*/*.zip").permitAll()
                        // Hosted provider release files; the CLIs send no credentials, the controller requires a ticket.
                        .requestMatchers(HttpMethod.GET, "/terraform/providers/v1/files/*/*/*/*").permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> {
                    AuthenticationManagerResolver<HttpServletRequest> authenticationManagerResolver = RegistryAuthenticationManagerResolver
                            .builder()
                            .issuerUri(issuerUri)
                            .dexAudiences(tokenProperties.isAudienceValidation()
                                    ? acceptedAudiences(openRegistryProperties.getClientId(), tokenProperties.getExtraAudiences())
                                    : List.of())
                            .patSecret(tokenProperties.getPat())
                            .internalSecret(tokenProperties.getInternal())
                            .terrakubeClient(terrakubeClient)
                            .tokenStatusClient(tokenStatusClient)
                            .federatedCacheExpireAfterWrite(openRegistryProperties.getFederatedCacheExpireAfterWrite())
                            .federatedCacheMaximumSize(openRegistryProperties.getFederatedCacheMaximumSize())
                            .providerManagerCacheExpireAfterWrite(openRegistryProperties.getProviderManagerCacheExpireAfterWrite())
                            .providerManagerCacheMaximumSize(openRegistryProperties.getProviderManagerCacheMaximumSize())
                            .patRevocationCacheTtlSeconds(openRegistryProperties.getPatRevocationCacheTtlSeconds())
                            .patRevocationCacheMaximumSize(openRegistryProperties.getPatRevocationCacheMaximumSize())
                            .objectMapper(objectMapper)
                            .build();
                    oauth2.authenticationManagerResolver(authenticationManagerResolver);
                });

        return http.build();
    }

    static List<String> acceptedAudiences(String clientId, String extraAudiences) {
        Stream<String> extraStream = extraAudiences == null ? Stream.empty() : Arrays.stream(extraAudiences.split(","));
        return Stream.concat(Stream.of(clientId), extraStream)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(audience -> !audience.isEmpty())
                .distinct()
                .toList();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(@Value("${io.terrakube.ui.fqdn:http://localhost:3000}") String uiDomain) {
        log.info("CORS for UI Domain {}", uiDomain);
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(List.of(uiDomain.split(",")));
        configuration.setAllowedHeaders(Arrays.asList("Access-Control-Allow-Headers", "Access-Control-Allow-Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers", "Origin", "Cache-Control", "Content-Type", "Authorization"));
        configuration.setAllowedMethods(Arrays.asList("DELETE", "GET", "POST", "PATCH", "PUT", "OPTIONS"));
        configuration.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
