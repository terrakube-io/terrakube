package io.terrakube.api.plugin.security.authentication.dex;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.terrakube.api.plugin.security.federated.FederatedTokenClaims;
import io.terrakube.api.repository.FederatedRepository;

import io.terrakube.api.repository.PatRepository;
import io.terrakube.api.repository.TeamTokenRepository;
import io.terrakube.api.rs.federated.Federated;
import io.terrakube.api.rs.federated.claim.FederatedClaimMatcher;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.token.group.Group;
import io.terrakube.api.rs.token.pat.Pat;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Builder
@Getter
@Setter
@Slf4j
public class DexAuthenticationManagerResolver implements AuthenticationManagerResolver<HttpServletRequest> {

    private static final String jwtTypePat = "Terrakube";
    private static final String jwtTypeInternal = "TerrakubeInternal";
    private String dexIssuerUri;
    private String mcpIssuer;
    private List<String> dexAudiences;
    private String patJwtSecret;
    private String internalJwtSecret;
    private PatRepository patRepository;
    private TeamTokenRepository teamTokenRepository;
    private FederatedRepository federatedRepository;
    private StepRepository stepRepository;
    private ObjectMapper objectMapper;


    // Avoids re-fetching issuer metadata from Dex on every request.
    @Builder.Default
    private final Map<String, JwtDecoder> decoderCache = new ConcurrentHashMap<>();

    @Override
    public AuthenticationManager resolve(HttpServletRequest request) {
        Map<String, Object> tokenAttributes = getJwtClaims(request);
        String issuer = FederatedTokenClaims.issuer(tokenAttributes);
        if (issuer.equals(mcpIssuer)) {
            throw new BadCredentialsException("MCP credentials are restricted to the MCP endpoint");
        }
        List<String> audiences = FederatedTokenClaims.audiences(tokenAttributes);
        log.debug("Issuer: {} Audiences: {}", issuer, audiences);

        // Only Terrakube-issued PAT and team tokens are stored in the revocation tables. External
        // OIDC providers are free to use a non-UUID jti and must never be rejected for doing so.
        if (jwtTypePat.equals(issuer) && !isTokenActive(claimAsString(tokenAttributes, "jti"))) {
            // A Terrakube token without an active row (revoked, unknown or missing jti) is rejected.
            throw new BadCredentialsException("Token is revoked or unknown");
        }

        boolean federatedCredentialFound = false;
        for (String audience : audiences) {
            List<Federated> federatedCredentials =
                    federatedRepository.findAllByIssuerUrlAndAudience(issuer, audience);
            federatedCredentialFound |= !federatedCredentials.isEmpty();
            for (Federated federated : federatedCredentials) {
                if (FederatedClaimMatcher.matchesClaims(federated, tokenAttributes)) {
                    log.debug("Federated issuer found: {}", federated.getIssuerUrl());
                    return new ProviderManager(new JwtAuthenticationProvider(getIssuerDecoder(federated.getIssuerUrl())));
                }
            }
        }

        if (federatedCredentialFound) {
            // A trusted issuer/audience pair with failed claim conditions is an explicit denial. Do
            // not silently retry it against Dex or expose which condition did not match.
            throw new BadCredentialsException("Federated token is not authorized");
        }

        return switch (issuer) {
            case jwtTypePat -> {
                log.debug("Using Terrakube Authentication Provider");
                ProviderManager delegate = new ProviderManager(
                        new JwtAuthenticationProvider(getJwtEncoder(jwtTypePat)));
                yield authentication -> {
                    Authentication result = delegate.authenticate(authentication);
                    stampLastUsed(result);
                    return result;
                };
            }
            case jwtTypeInternal -> {
                log.debug("Using Terrakube Internal Authentication Provider");
                yield new ProviderManager(new JwtAuthenticationProvider(getJwtEncoder(jwtTypeInternal)));
            }
            default -> {
                log.debug("Using Dex JWT Authentication Provider");
                yield new ProviderManager(new JwtAuthenticationProvider(getDexDecoder()));
            }
        };
    }

    // An empty dexAudiences list keeps the previous behaviour (issuer and expiry checks only).
    private JwtDecoder getDexDecoder() {
        JwtDecoder issuerDecoder = getIssuerDecoder(this.dexIssuerUri);
        if (dexAudiences == null || dexAudiences.isEmpty()) {
            return issuerDecoder;
        }
        return token -> {
            Jwt jwt = issuerDecoder.decode(token);
            List<String> audiences = jwt.getAudience();
            if (audiences == null || audiences.stream().noneMatch(dexAudiences::contains)) {
                throw new BadJwtException("Token audience is not accepted");
            }
            return jwt;
        };
    }

    private static final long LAST_USED_THROTTLE_MS = 60 * 60 * 1000L;

    // Records "this PAT was used" without a write on every request: only touch the row when
    // last_used_at is null or older than an hour. Never fails the request on a write error.
    private void stampLastUsed(Authentication result) {
        try {
            if (!(result instanceof JwtAuthenticationToken jwt)) {
                return;
            }
            if (!jwtTypePat.equals(jwt.getToken().getClaimAsString("iss"))) {
                return;
            }
            String jti = jwt.getToken().getId();
            if (jti == null) {
                return;
            }
            long now = System.currentTimeMillis();
            patRepository.stampLastUsed(UUID.fromString(jti), new Date(now), new Date(now - LAST_USED_THROTTLE_MS));
        } catch (Exception e) {
            log.debug("Could not stamp PAT last_used_at: {}", e.getMessage());
        }
    }

    // computeIfAbsent drops failed mappings, so a failed fetch is retried next request.
    private JwtDecoder getIssuerDecoder(String issuerUri) {
        return decoderCache.computeIfAbsent(issuerUri, uri -> {
            try {
                return JwtDecoders.fromIssuerLocation(uri);
            } catch (RuntimeException ex) {
                log.warn("Unable to load JWT decoder metadata from issuer {}: {}", uri, ex.getMessage());
                // AuthenticationException -> clean 401 instead of an unhandled 500.
                throw new AuthenticationServiceException("Unable to reach identity provider", ex);
            }
        });
    }

    private JwtDecoder getJwtEncoder(String issuerType) {
        String cacheKey = "secret:" + issuerType;
        JwtDecoder cached = decoderCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        String jwtSecret = (issuerType.equals(jwtTypePat) ? patJwtSecret : internalJwtSecret);
        byte[] secretBytes = Decoders.BASE64URL.decode(jwtSecret);
        SecretKey jwtSecretKey = Keys.hmacShaKeyFor(secretBytes);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(getMacAlgorithm(secretBytes.length))
                .build();
        if (jwtTypeInternal.equals(issuerType) && stepRepository != null) {
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    new JwtTimestampValidator(),
                    jwt -> {
                        String purpose = jwt.getClaimAsString("executorPurpose");
                        return "registry".equals(purpose) || "state".equals(purpose)
                                ? org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.failure(
                                    new org.springframework.security.oauth2.core.OAuth2Error("invalid_token"))
                                : org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.success();
                    },
                    new ActiveStepTokenValidator(stepRepository)
            ));
        }
        decoderCache.putIfAbsent(cacheKey, decoder);
        return decoderCache.get(cacheKey);
    }

    private MacAlgorithm getMacAlgorithm(int keyLengthBytes) {
        if (keyLengthBytes >= 64) {
            return MacAlgorithm.HS512;
        } else if (keyLengthBytes >= 48) {
            return MacAlgorithm.HS384;
        } else {
            return MacAlgorithm.HS256;
        }
    }

    private Map<String, Object> getJwtClaims(HttpServletRequest request) {
        String authorization = request.getHeader("authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return Collections.emptyMap();
        }
        String[] chunksToken = authorization.substring("Bearer ".length()).split("\\.");
        if (chunksToken.length != 3) {
            return Collections.emptyMap();
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(chunksToken[1]), StandardCharsets.UTF_8);
            return objectMapper.readValue(payload, HashMap.class);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            log.debug("Unable to parse JWT claims: {}", ex.getMessage());
            return Collections.emptyMap();
        }
    }

    private String claimAsString(Map<String, Object> tokenAttributes, String claim) {
        Object value = tokenAttributes.get(claim);
        return value instanceof String ? (String) value : "";
    }

    private boolean isTokenActive(String tokenId) {
        UUID id;
        try {
            id = UUID.fromString(tokenId);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        Optional<Pat> searchPat = patRepository.findById(id);
        if (searchPat.isPresent()) {
            return !searchPat.get().isDeleted();
        }
        Optional<Group> searchGroupToken = teamTokenRepository.findById(id);
        return searchGroupToken.isPresent() && !searchGroupToken.get().isDeleted();
    }
}
