package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PullIdentityTest {
    @Test
    void authenticationReturnsConnectionBeforeVerifyingProof() {
        try (var pool = new com.zaxxer.hikari.HikariDataSource()) {
            pool.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID());
            pool.setMaximumPoolSize(1);
            var db = new JdbcTemplate(pool);
            var runner = UUID.randomUUID();
            db.execute("create table pull_runner(runner_id varchar, agent_id varchar, verify_key varchar, runner_state varchar)");
            db.update("insert into pull_runner values (?, 'agent', 'key', 'ACTIVE')", runner.toString());
            var identity = spy(new PullIdentity(db, null));
            doAnswer(invocation -> {
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                return "argument";
            }).when(identity).verify("proof", "key", runner.toString(), "request");
            assertEquals("argument", identity.authenticate(runner, "request", "proof").argument());
        }
    }

    @Test
    void retryAfterLostRegistrationResponseRecoversOfflineButCannotUndoAdminActions() {
        var db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
        db.execute("create table pull_authority(agent_id varchar, enrollment varchar)");
        db.execute("create table pull_runner(agent_id varchar, runner_id varchar, key_hash varchar, runner_state varchar)");
        db.update("insert into pull_authority values ('agent',?)", PullIdentity.digest("credential"));
        db.update("insert into pull_runner values ('agent','runner',?,'OFFLINE')", PullIdentity.digest("key"));
        var identity = spy(new PullIdentity(db, null));
        doReturn("").when(identity).verify("proof", "key", PullIdentity.digest("key"), "register");
        assertEquals("runner", identity.register("credential", "key", "proof"));
        for (String state : java.util.List.of("DRAINING", "REVOKED")) {
            db.update("update pull_runner set runner_state=?", state);
            assertThrows(ResponseStatusException.class, () -> identity.register("credential", "key", "proof"));
        }
    }

    @Test
    void proofBindsRunnerOperationAndArgumentAndCanOnlyBeConsumedOnce() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock();
        when(redis.opsForValue()).thenReturn(values);
        var identity = new PullIdentity(null, redis);
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        String key = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        String id = UUID.randomUUID().toString();
        String nonce = UUID.randomUUID().toString();
        when(values.setIfAbsent("pull-proof:" + nonce, "1", Duration.ofMinutes(2)))
                .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("offline"))
                .thenReturn(true, false);
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                .subject(id).audience("terrakube-pull-v1").jwtID(nonce).issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 60000))
                .claim("action", "claim").claim("argument", "offer").build());
        token.sign(new RSASSASigner(keys.getPrivate()));
        String proof = token.serialize();
        assertThrows(ResponseStatusException.class, () -> identity.verify(proof, key, id, "complete"));
        assertThrows(ResponseStatusException.class, () -> identity.verify(proof, key, "other", "claim"));
        assertThrows(ResponseStatusException.class, () -> identity.verify("invalid", key, id, "claim"));
        verifyNoInteractions(values);
        var unavailable = assertThrows(ResponseStatusException.class, () -> identity.verify(proof, key, id, "claim"));
        assertEquals(503, unavailable.getStatusCode().value());
        assertEquals("offer", identity.verify(proof, key, id, "claim"));
        assertThrows(ResponseStatusException.class, () -> identity.verify(proof, key, id, "claim"));
    }
}
