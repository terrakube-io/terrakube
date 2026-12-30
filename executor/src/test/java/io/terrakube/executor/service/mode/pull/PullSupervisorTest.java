package io.terrakube.executor.service.mode.pull;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;

import java.security.interfaces.RSAPublicKey;

import static org.junit.jupiter.api.Assertions.*;

class PullSupervisorTest {
    @Test
    void requiresHttpsWithoutInlineCredentials() {
        assertThrows(IllegalArgumentException.class, () -> new PullSupervisor("http://api.example.org"));
        assertThrows(IllegalArgumentException.class, () -> new PullSupervisor("https://user@api.example.org"));
        assertDoesNotThrow(() -> new PullSupervisor("https://api.example.org"));
    }

    @Test
    void retriesHaveDistinctProofs() throws Exception {
        var keys = PullSupervisor.generate();
        var first = SignedJWT.parse(PullSupervisor.proof(keys.getPrivate(), "runner", "request", "worker"));
        var second = SignedJWT.parse(PullSupervisor.proof(keys.getPrivate(), "runner", "request", "worker"));
        assertTrue(first.verify(new RSASSAVerifier((RSAPublicKey) keys.getPublic())));
        assertNotEquals(first.getJWTClaimsSet().getJWTID(), second.getJWTClaimsSet().getJWTID());
        assertEquals("worker", first.getJWTClaimsSet().getStringClaim("argument"));
    }
}
