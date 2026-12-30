package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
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
        when(values.setIfAbsent("pull-proof:" + nonce, "1", Duration.ofMinutes(2))).thenReturn(true, false);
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
        assertEquals("offer", identity.verify(proof, key, id, "claim"));
        assertThrows(ResponseStatusException.class, () -> identity.verify(proof, key, id, "claim"));
    }
}
