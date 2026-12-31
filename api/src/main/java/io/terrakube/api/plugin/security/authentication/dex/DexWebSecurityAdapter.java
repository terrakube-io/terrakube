package io.terrakube.api.plugin.security.authentication.dex;

import io.terrakube.api.plugin.announcement.ServerTimeResponseFilter;
import io.terrakube.api.plugin.logs.StepLogResponses;
import io.terrakube.api.plugin.token.login.TerraformLoginProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.token.TokenProperties;
import io.terrakube.api.repository.FederatedRepository;

import io.terrakube.api.repository.StepRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import io.terrakube.api.repository.PatRepository;
import io.terrakube.api.repository.TeamTokenRepository;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

@Slf4j
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true, securedEnabled = true, jsr250Enabled = true)
public class DexWebSecurityAdapter {
        // Scope the authenticated runner before the general authenticated() rule.
        private static final RequestMatcher REMOTE_STATE_READS = new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/remote/tfe/v2/ping"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/remote/tfe/v2/organizations/*/entitlement-set"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/remote/tfe/v2/organizations/*/workspaces/*"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/remote/tfe/v2/workspaces/*/current-state-version"),
                PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/tfstate/v1/organization/*/workspace/*/state/terraform.tfstate"));

        private static final RequestMatcher REJECTION_DOWNLOAD = PathPatternRequestMatcher.pathPattern(
                HttpMethod.GET, "/remote/tfe/v2/configuration-versions/{id}/terraformContent.tar.gz");

        private static boolean outsideArchiveScope(HttpServletRequest request) {
                if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)
                        || !io.terrakube.api.plugin.security.token.InternalTokenMintingService.REJECTION_ARCHIVE
                                .equals(jwt.getTokenAttributes().get("executorPurpose"))) return false;
                var match = REJECTION_DOWNLOAD.matcher(request);
                return !match.isMatch() || !match.getVariables().get("id").equals(jwt.getTokenAttributes().get("configurationVersion"));
        }

        private static boolean outsideRemoteStateScope(HttpServletRequest request) {
                return SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt
                        && "remote-state-read".equals(jwt.getTokenAttributes().get("executorPurpose"))
                        && !REMOTE_STATE_READS.matches(request);
        }

        @Bean
        @Order(0)
        public SecurityFilterChain filterChainTerraformLogin(HttpSecurity http) throws Exception {
                return http.securityMatchers(
                                requestMatcherConfigurer ->
                                        requestMatcherConfigurer
                                                .requestMatchers(HttpMethod.GET, "/.well-known/terraform.json")
                        ).authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                        .build();
        }

        @Bean
        @Order(1)
        public SecurityFilterChain filterChainOauthBroker(HttpSecurity http,
                                                          TerraformLoginProperties loginProperties) throws Exception {
                // No .cors() here on purpose: the broker is a server-rendered browser flow
                // (top-level redirects + a same-origin form POST), not an XHR API. A CorsFilter
                // would reject the consent POST's Origin header before the controller's own
                // Origin/Referer check runs.
                http.securityMatcher("/oauth/**")
                                .csrf(csrf -> csrf.disable());
                if (loginProperties.isEnabled()) {
                        // The broker endpoints authenticate themselves via the signed session
                        // cookie / PKCE / auth code; no Spring Security auth is applied here.
                        http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
                } else {
                        // Feature off: the whole /oauth/** tree is invisible (404), not 401/403.
                        http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll())
                                .exceptionHandling(ex -> {
                                        ex.authenticationEntryPoint((req, res, e) -> res.setStatus(404));
                                        ex.accessDeniedHandler((req, res, e) -> res.setStatus(404));
                                });
                }
                return http.build();
        }

        @Bean
        @Order(2)
        public SecurityFilterChain filterChain(HttpSecurity http,
                                               io.terrakube.api.plugin.routing.PublicUrls urls,
                                               TokenProperties tokenProperties,
                                               ObjectMapper objectMapper,
                                               PatRepository patRepository,
                                               TeamTokenRepository teamTokenRepository, FederatedRepository federatedRepository,
                                               StepRepository stepRepository) throws Exception {
                http.cors(Customizer.withDefaults())
                                .csrf(crsf -> crsf.ignoringRequestMatchers("/remote/tfe/v2/configuration-versions/*",
                                                "/tfstate/v1/archive/*/terraform.tfstate",
                                                "/tfstate/v1/archive/*/terraform.json.tfstate",
                                                "/tfstate/v1/organization/*/workspace/*/backend/terraform.tfstate",
                                                "/api/v1/internal/executor/claim",
                                                "/webhook/v1/**", "/webhook/v2/**"))
                                .authorizeHttpRequests(authz -> {
                                        authz
                                                        .requestMatchers(DexWebSecurityAdapter::outsideArchiveScope).denyAll()
                                                        .requestMatchers(DexWebSecurityAdapter::outsideRemoteStateScope).denyAll()
                                                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                                                        .requestMatchers("/actuator/**").permitAll()
                                                        .requestMatchers("/error").permitAll()
                                                        .requestMatchers("/callback/v1/**").permitAll()
                                                        .requestMatchers("/webhook/v1/**").permitAll()
                                                        .requestMatchers("/webhook/v2/**").permitAll()
                                                        .requestMatchers("/.well-known/terraform.json").permitAll()
                                                        .requestMatchers("/.well-known/openid-configuration")
                                                        .permitAll()
                                                        .requestMatchers("/.well-known/jwks").permitAll()
                                                        .requestMatchers("/remote/tfe/v2/ping").permitAll()
                                                        .requestMatchers(HttpMethod.PUT,
                                                                        "/remote/tfe/v2/configuration-versions/*")
                                                        .permitAll()
                                                        .requestMatchers(HttpMethod.PUT,
                                                                        "/tfstate/v1/archive/*/terraform.tfstate")
                                                        .permitAll()
                                                        .requestMatchers(HttpMethod.PUT,
                                                                        "/tfstate/v1/archive/*/terraform.json.tfstate")
                                                        .permitAll()
                                                        .requestMatchers("/tfstate/v1/organization/*/workspace/*/backend/terraform.tfstate")
                                                        .permitAll()
                                                        .requestMatchers("/remote/tfe/v2/plans/logs/**").permitAll()
                                                        .requestMatchers("/remote/tfe/v2/applies/logs/**").permitAll()
                                                        .requestMatchers("/app/*/*/runs/*").permitAll()
                                                        // The WebSocket handshake itself carries no Authorization header - browsers can't set
                                                        // custom headers on a WebSocket upgrade request. Auth happens over the GraphQL-WS
                                                        // connection_init message instead, via AuthenticationWebSocketInterceptor.
                                                        .requestMatchers("/subscriptions").permitAll()
                                        .requestMatchers("/tofu/index.json").permitAll()
                                        .requestMatchers("/terraform/index.json").permitAll()
                                        .requestMatchers(HttpMethod.GET, "/public/v1/announcements").permitAll()
                                        .requestMatchers(HttpMethod.POST, "/api/v1/internal/executor/claim").permitAll()
                                        .anyRequest().authenticated();
                                })
                                .oauth2ResourceServer(oauth2 -> {
                                        AuthenticationManagerResolver<HttpServletRequest> authenticationManagerResolver = DexAuthenticationManagerResolver
                                                        .builder()
                                                        .dexIssuerUri(tokenProperties.getIssuerUri())
                                                        .mcpIssuer(urls.apiBaseUrl() + "/mcp")
                                                        .dexAudiences(tokenProperties.isAudienceValidation()
                                                                ? acceptedAudiences(tokenProperties.getClientId(), tokenProperties.getExtraAudiences())
                                                                : List.of())
                                                        .patJwtSecret(tokenProperties.getPat())
                                                        .internalJwtSecret(tokenProperties.getInternal())
                                                        .patRepository(patRepository)
                                                        .teamTokenRepository(teamTokenRepository)
                                                        .federatedRepository(federatedRepository)
                                                        .stepRepository(stepRepository)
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
        CorsConfigurationSource corsConfigurationSource(
                        @Value("${io.terrakube.ui.url:http://localhost:3000}") String uiURL) {
                log.info("Loading CORS {}", uiURL);
                CorsConfiguration configuration = new CorsConfiguration();
                configuration.setAllowedOrigins(List.of(uiURL.split(",")));
                configuration.setAllowCredentials(true);
                configuration.setAllowedHeaders(
                                Arrays.asList("Access-Control-Allow-Headers", "Access-Control-Allow-Origin",
                                                "Access-Control-Request-Method", "Access-Control-Request-Headers",
                                                "Origin", "Cache-Control",
                                                "Content-Type", "Accept", "Authorization", HttpHeaders.RANGE,
                                                "X-TFC-Token", "X-TFC-Url"));
                configuration.setAllowedMethods(
                                Arrays.asList("DELETE", "GET", "HEAD", "POST", "PATCH", "PUT", "OPTIONS"));
                // The UI reads this header to tell that a step log is only the part that was saved,
                // Content-Range for partial step-log tail fetches, and X-Server-Time for announcement schedule windows.
                configuration.setExposedHeaders(List.of(
                                StepLogResponses.INCOMPLETE_HEADER,
                                ServerTimeResponseFilter.SERVER_TIME_HEADER,
                                HttpHeaders.CONTENT_RANGE));
                UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
                source.registerCorsConfiguration("/**", configuration);
                return source;
        }
}
