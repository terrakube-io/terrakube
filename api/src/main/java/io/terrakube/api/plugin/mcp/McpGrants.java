package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.token.login.DexExchangeClient.Grant;
import io.terrakube.api.plugin.token.login.PkceUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import io.terrakube.api.plugin.security.encryption.AesGcm;
import javax.crypto.KDF;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.text.ParseException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
@ConditionalOnProperty(name = "io.terrakube.mcp.enabled", havingValue = "true")
final class McpGrants {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private static final String FORMAT = "v2:";
    private final byte[] signingKey;
    private final AesGcm cipher;
    final String base;
    final String resource;

    McpGrants(JdbcTemplate db, ObjectMapper mapper, PublicUrls urls,
              @Value("${io.terrakube.mcp.secret}") String secret,
              @Value("${io.terrakube.token.pat}") String pat,
              @Value("${io.terrakube.token.internal}") String internal) {
        this.db = db;
        this.mapper = mapper;
        base = urls.apiBaseUrl();
        resource = base + "/mcp";
        byte[] root = Base64.getDecoder().decode(secret);
        if (root.length < 32 || secret.equals(pat) || secret.equals(internal)) {
            throw new IllegalStateException("McpSecret requires a dedicated base64 key of at least 32 bytes");
        }
        try {
            signingKey = derive(root, "terrakube/mcp/v2/jwt-signing");
            cipher = new AesGcm(new SecretKeySpec(derive(root, "terrakube/mcp/v2/grant-encryption"), "AES"));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize MCP keys", e);
        } finally {
            Arrays.fill(root, (byte) 0);
        }
    }

    private static byte[] derive(byte[] root, String purpose) throws GeneralSecurityException {
        var parameters = HKDFParameterSpec.ofExtract()
                .addIKM(root)
                .thenExpand(purpose.getBytes(StandardCharsets.UTF_8), 32);
        return KDF.getInstance("HKDF-SHA256").deriveData(parameters);
    }

    // Spring classifies connection failures as resource failures, even when non-transient.
    static boolean unavailable(DataAccessException failure) {
        return failure instanceof DataAccessResourceFailureException
                || failure instanceof TransientDataAccessException
                || failure instanceof RecoverableDataAccessException;
    }

    static long now() { return Instant.now().getEpochSecond(); }

    String save(String kind, Object payload, long expires) {
        String token = PkceUtil.generateCodeVerifier();
        try {
            db.update("insert into mcp_grant (grant_hash,grant_kind,payload,expires_at) values (?,?,?,?)",
                hash(token),kind,FORMAT + cipher.encrypt(mapper.writeValueAsString(payload)),expires);
            return token;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | GeneralSecurityException _) {
            throw new IllegalStateException("Invalid grant");
        }
    }

    static String hash(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{64}")) throw new IllegalArgumentException();
        return PkceUtil.codeChallengeS256(token);
    }

    <T> T get(String kind, String token, Class<T> type) {
        var rows = db.queryForList("select payload from mcp_grant where grant_hash=? and grant_kind=? and expires_at>?",
            String.class,hash(token),kind,now());
        if (rows.isEmpty()) throw new IllegalArgumentException();
        try {
            String payload = Objects.requireNonNull(rows.getFirst());
            if (!payload.startsWith(FORMAT)) throw new IllegalArgumentException();
            return Objects.requireNonNull(mapper.readValue(cipher.decrypt(payload.substring(FORMAT.length())),type));
        } catch (Exception _) {
            // A stored grant we cannot decode is a server failure, not an unknown token.
            throw new IllegalStateException("Unreadable MCP grant");
        }
    }

    boolean consume(String kind, String token) {
        return db.update("update mcp_grant set consumed=1 where grant_hash=? and grant_kind=? and consumed=0 and expires_at>?",
            hash(token),kind,now()) == 1;
    }

    void revoke(String session) {
        db.update("delete from mcp_grant where grant_hash=? and grant_kind='session'",hash(session));
    }

    void checkSession(String session) {
        get("session",session,String.class);
    }

    boolean capacity(String kind, int limit) {
        return db.queryForObject("select count(*) from mcp_grant where grant_kind=?",Integer.class,kind) < limit;
    }

    @Scheduled(fixedDelay = 300000)
    void cleanup() {
        db.update("delete from mcp_grant where expires_at<=?",now());
    }

    String issue(Grant grant, String client, String session, long expires) throws JOSEException {
        var user = grant.identity();
        var claims = new JWTClaimsSet.Builder().issuer(resource).audience(resource).subject(grant.subject())
            .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.ofEpochSecond(expires))).jwtID(UUID.randomUUID().toString())
            .claim("client_id",client).claim("sid",session).claim("scope","mcp:read")
            .claim("name",user.name() == null ? user.email() : user.name())
            .claim("email",user.email()).claim("groups",user.groups()).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(new JOSEObjectType("at+jwt")).build(),claims);
        jwt.sign(new MACSigner(signingKey));
        return jwt.serialize();
    }

    Jwt verify(String token) throws ParseException, JOSEException {
        SignedJWT jwt = SignedJWT.parse(token);
        if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm())
                || !new JOSEObjectType("at+jwt").equals(jwt.getHeader().getType())
                || !jwt.verify(new MACVerifier(signingKey))) throw new SecurityException();
        var claims = jwt.getJWTClaimsSet();
        if (!resource.equals(claims.getIssuer()) || !List.of(resource).equals(claims.getAudience())
                || !"mcp:read".equals(claims.getStringClaim("scope"))
                || !claims.getExpirationTime().toInstant().isAfter(Instant.now())) throw new SecurityException();
        checkSession(claims.getStringClaim("sid"));
        return Jwt.withTokenValue(token).headers(h -> h.putAll(jwt.getHeader().toJSONObject()))
            .claims(c -> c.putAll(claims.getClaims())).issuer(resource).issuedAt(claims.getIssueTime().toInstant())
            .expiresAt(claims.getExpirationTime().toInstant()).build();
    }
}
