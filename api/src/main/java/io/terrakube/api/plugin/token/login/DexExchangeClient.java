package io.terrakube.api.plugin.token.login;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.token.TokenProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
public class DexExchangeClient {
    private static final String REFRESH_TOKEN = "refresh_token";


    private final TerraformLoginProperties loginProperties;
    private final String issuerUri;
    private final String tokenUrl;
    private final String dexClientId;
    private final JwtDecoder jwtDecoder;
    private final ObjectMapper objectMapper;
    private final WebClient webClient = WebClient.builder()
        .clientConnector(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(5), Duration.ofSeconds(10)))
        .build();

    @Autowired
    public DexExchangeClient(TerraformLoginProperties loginProperties,
                             TokenProperties tokenProperties,
                             ObjectMapper objectMapper) {
        String issuerUri = tokenProperties.getIssuerUri();
        String dexTokenUrl = loginProperties.getDexTokenUrl();
        String dexJwkSetUrl = loginProperties.getDexJwkSetUrl();
        this.loginProperties = loginProperties;
        this.issuerUri = issuerUri.endsWith("/") ? issuerUri.substring(0, issuerUri.length() - 1) : issuerUri;
        this.tokenUrl = dexTokenUrl == null || dexTokenUrl.isBlank()
            ? this.issuerUri + "/token"
            : dexTokenUrl;
        this.dexClientId = tokenProperties.getClientId();
        this.objectMapper = objectMapper;
        String jwkSetUrl = dexJwkSetUrl == null || dexJwkSetUrl.isBlank()
            ? this.issuerUri + "/keys"
            : dexJwkSetUrl;
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUrl).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(this.issuerUri));
        this.jwtDecoder = decoder;
    }

    public String issuerUri() {
        return issuerUri;
    }

    public String buildAuthorizeRedirect(String state, String codeChallenge) {
        return buildAuthorizeRedirect(state, codeChallenge, loginProperties.getCallbackUrl(), false);
    }

    public String buildAuthorizeRedirect(String state, String codeChallenge, String callback, boolean offline) {
        String q = "response_type=code"
            + "&client_id=" + enc(dexClientId)
            + "&redirect_uri=" + enc(callback)
            + "&scope=" + enc("openid profile email groups" + (offline ? " offline_access" : ""))
            + "&code_challenge=" + enc(codeChallenge)
            + "&code_challenge_method=S256"
            + "&state=" + enc(state);
        return issuerUri + "/auth?" + q;
    }

    public DexIdentity exchange(String code, String codeVerifier) {
        return exchange(code, codeVerifier, loginProperties.getCallbackUrl()).identity();
    }

    public record Grant(DexIdentity identity, String subject, String refreshToken) {}

    public Grant refresh(String token) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", REFRESH_TOKEN);
        form.add(REFRESH_TOKEN, token);
        form.add("client_id", dexClientId);
        return requestGrant(form);
    }

    public Grant exchange(String code, String codeVerifier, String callback) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", callback);
        form.add("client_id", dexClientId);
        form.add("code_verifier", codeVerifier);

        return requestGrant(form);
    }

    private Grant requestGrant(MultiValueMap<String, String> form) {
        String body;
        try {
            body = webClient.post().uri(tokenUrl)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .bodyValue(form)
                .retrieve()
                .bodyToMono(String.class)
                .block();
        } catch (Exception e) {
            throw new BrokerUpstreamException("Dex token exchange failed", e);
        }

        try {
            JsonNode json = objectMapper.readTree(body);
            String idToken = json.path("id_token").asText(null);
            if (idToken == null) {
                throw new BrokerUpstreamException("Dex response missing id_token");
            }
            Jwt claims = jwtDecoder.decode(idToken);
            if (!claims.getAudience().contains(dexClientId)) {
                throw new BrokerUpstreamException("id_token audience mismatch");
            }
            String email = claims.getClaimAsString("email");
            if (email == null || email.isBlank()) {
                throw new BrokerUpstreamException("id_token missing email");
            }
            List<String> groups = claims.getClaimAsStringList("groups");
            return new Grant(new DexIdentity(
                email,
                claims.getClaimAsString("name"),
                groups == null ? List.of() : new ArrayList<>(groups)), claims.getSubject(), json.path(REFRESH_TOKEN).asText(null));
        } catch (BrokerUpstreamException e) {
            throw e;
        } catch (JwtException e) {
            throw new BrokerUpstreamException("Dex id_token validation failed", e);
        } catch (Exception e) {
            throw new BrokerUpstreamException("Could not parse Dex id_token", e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
