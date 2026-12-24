package io.terrakube.api.plugin.vcs.controller;

import java.time.Instant;
import java.util.Map;

import io.terrakube.api.plugin.routing.PublicUrls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = VcsConfigurationControllerSecurityTest.Config.class)
class VcsConfigurationControllerSecurityTest {

    @Autowired
    private VcsConfigurationController controller;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void allowsExternalUser() {
        authenticate(Map.of("iss", "https://dex.example.com"));

        assertEquals("https://public.example.com", controller.configuration().getBody().get("oauthBaseUrl"));
    }

    @Test
    void deniesInternalExecutorToken() {
        authenticate(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)"));

        assertThrows(AccessDeniedException.class, () -> controller.configuration());
    }

    private static void authenticate(Map<String, Object> claims) {
        Jwt jwt = new Jwt("token", Instant.now(), Instant.now().plusSeconds(60), Map.of("alg", "RS256"), claims);
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @Configuration
    @EnableMethodSecurity
    static class Config {

        @Bean
        VcsConfigurationAccessService vcsConfigurationAccessService() {
            return new VcsConfigurationAccessService();
        }

        @Bean
        PublicUrls publicUrls() {
            return new PublicUrls("", "public.example.com", "", "");
        }

        @Bean
        VcsConfigurationController vcsConfigurationController(PublicUrls publicUrls) {
            return new VcsConfigurationController(publicUrls);
        }
    }
}
