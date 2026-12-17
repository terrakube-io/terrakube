package io.terrakube.api.plugin.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import io.terrakube.common.ssh.SshHostKeyPins;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class InternalSshHostKeyPinControllerTest {

    private static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAfuCHKVTjquxvt6CM6tdG4SLp1Btn/nOeHHE5UOzRdf";

    private final SshHostKeyPins pins = mock(SshHostKeyPins.class);
    private final InternalSshHostKeyPinController controller = new InternalSshHostKeyPinController(pins);

    private static JwtAuthenticationToken jwtAuth(Map<String, Object> claims) {
        return new JwtAuthenticationToken(new Jwt("token", Instant.now(), Instant.now().plusSeconds(600),
                Map.of("alg", "HS256"), claims));
    }

    private static JwtAuthenticationToken registryService() {
        return jwtAuth(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (REGISTRY)"));
    }

    @Test
    void theRegistryReadsAPinnedKey() {
        when(pins.find("[git.example.com]:2222")).thenReturn(Optional.of(KEY));

        ResponseEntity<InternalSshHostKeyPinController.PinnedHostKey> response =
                controller.getPin("[git.example.com]:2222", registryService());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().key()).isEqualTo(KEY);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    }

    @Test
    void anUnpinnedHostIsNotFound() {
        when(pins.find("git.example.com")).thenReturn(Optional.empty());

        assertThat(controller.getPin("git.example.com", registryService()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void onlyTheRegistryServiceMayReadPins() {
        JwtAuthenticationToken user = jwtAuth(Map.of("iss", "https://dex.example.com", "sub", "user@example.com"));
        JwtAuthenticationToken executor = jwtAuth(Map.of("iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)", "jobId", "1"));

        assertThat(controller.getPin("git.example.com", user).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getPin("git.example.com", executor).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getPin("git.example.com", new TestingAuthenticationToken("x", "y")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getPin("git.example.com", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(pins);
    }

    @Test
    void aBlankOrOversizedHostIsRejected() {
        assertThat(controller.getPin(" ", registryService()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(controller.getPin("a".repeat(301), registryService()).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(pins);
    }
}
