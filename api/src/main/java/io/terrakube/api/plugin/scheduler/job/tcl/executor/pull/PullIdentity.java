package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.EnvelopeCrypto;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PullIdentity {
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;

    record Runner(String id, String agent) { }

    static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    static String digest(String secret) {
        if (secret == null || secret.isBlank() || secret.length() > 1024) throw denied();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // The signed JWT contains the operation and the entire argument. It is never an API bearer token.
    String verify(String proof, String publicKey, String subject, String action) {
        try {
            if (proof.length() > 4096) throw denied();
            SignedJWT jwt = SignedJWT.parse(proof);
            if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())
                    || !jwt.verify(new RSASSAVerifier(EnvelopeCrypto.parseAndValidateRsaPublicKey(publicKey)))) throw denied();
            var claims = jwt.getJWTClaimsSet();
            long now = System.currentTimeMillis();
            if (!subject.equals(claims.getSubject()) || !claims.getAudience().equals(java.util.List.of("terrakube-pull-v1"))
                    || !action.equals(claims.getStringClaim("action"))
                    || claims.getIssueTime().getTime() > now + 5000
                    || claims.getIssueTime().getTime() < now - 60000
                    || claims.getExpirationTime().getTime() <= now) throw denied();
            UUID nonce = UUID.fromString(claims.getJWTID());
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("pull-proof:" + nonce, "1", Duration.ofMinutes(2)))) {
                throw denied();
            }
            String argument = claims.getStringClaim("argument");
            if (argument == null || argument.length() > 1024) throw denied();
            return argument;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Replay protection unavailable", unavailable);
        } catch (Exception _) {
            throw denied();
        }
    }

    @Transactional
    public String register(String credential, String key, String proof) {
        String hash = digest(key);
        String agent = db.queryForList("select agent_id from pull_authority where enrollment=?", String.class,
                digest(credential)).stream().findFirst().orElseThrow(PullIdentity::denied);
        verify(proof, key, hash, "register");
        if (db.update("update pull_authority set enrollment=enrollment where agent_id=? and enrollment=?",
                agent, digest(credential)) != 1) throw denied();
        var existing = db.queryForList("select runner_id from pull_runner where agent_id=? and key_hash=? and runner_state in ('ACTIVE','OFFLINE')",
                String.class, agent, hash);
        if (!existing.isEmpty()) return existing.getFirst();
        if (!db.queryForList("select runner_id from pull_runner where key_hash=?", String.class, hash).isEmpty()) {
            throw denied();
        }
        String id = UUID.randomUUID().toString();
        db.update("""
                insert into pull_runner (runner_id,agent_id,key_hash,verify_key,runner_state,last_seen,poll_until)
                values (?,?,?,?,'ACTIVE',?,0)
                """, id, agent, hash, key, System.currentTimeMillis());
        return id;
    }

    record Command(Runner runner, String argument) { }

    private record VerificationKey(String agent, String key) {}

    Command authenticate(UUID id, String action, String proof) {
        var identity = db.query("select agent_id,verify_key from pull_runner where runner_id=? and runner_state in ('ACTIVE','DRAINING','OFFLINE')",
                (rs, row) -> new VerificationKey(rs.getString(1), rs.getString(2)), id.toString())
                .stream().findFirst().orElseThrow(PullIdentity::denied);
        // Return the JDBC connection before RSA verification and the Redis round trip.
        return new Command(new Runner(id.toString(), identity.agent()), verify(proof, identity.key(), id.toString(), action));
    }
}
