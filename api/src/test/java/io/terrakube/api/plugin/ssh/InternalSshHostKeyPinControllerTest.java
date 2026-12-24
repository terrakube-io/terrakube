package io.terrakube.api.plugin.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.common.ssh.SshHostKeyPins;
import org.junit.jupiter.api.BeforeEach;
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
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final InternalSshHostKeyPinController controller =
            new InternalSshHostKeyPinController(pins, new ExecutorServiceScope(jobRepository));

    @BeforeEach
    void setupActiveJob() {
        Job activeJob = new Job();
        activeJob.setId(1);
        activeJob.setStatus(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(activeJob));
    }

    private static JwtAuthenticationToken jwtAuth(Map<String, Object> claims) {
        return new JwtAuthenticationToken(new Jwt("token", Instant.now(), Instant.now().plusSeconds(600),
                Map.of("alg", "HS256"), claims));
    }

    private static JwtAuthenticationToken registryService() {
        return jwtAuth(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (REGISTRY)"));
    }

    private static JwtAuthenticationToken executorService() {
        return jwtAuth(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)", "jobId", "1"));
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
    void anExecutorServiceTokenReadsAPinnedKey() {
        when(pins.find("[git.example.com]:2222")).thenReturn(Optional.of(KEY));

        ResponseEntity<InternalSshHostKeyPinController.PinnedHostKey> response =
                controller.getPin("[git.example.com]:2222", executorService());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().key()).isEqualTo(KEY);
    }

    @Test
    void anUnpinnedHostIsNotFound() {
        when(pins.find("git.example.com")).thenReturn(Optional.empty());

        assertThat(controller.getPin("git.example.com", registryService()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void onlyRegistryAndExecutorServiceTokensMayReadPins() {
        JwtAuthenticationToken user = jwtAuth(Map.of("iss", "https://dex.example.com", "sub", "user@example.com"));
        JwtAuthenticationToken workspaceExecutor = jwtAuth(Map.of("iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)", "workspaceId", "ws-1", "jobId", "1"));

        assertThat(controller.getPin("git.example.com", user).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getPin("git.example.com", workspaceExecutor).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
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

    @Test
    void joblessOrTerminalExecutorServiceTokensAreRejected() {
        JwtAuthenticationToken jobless = jwtAuth(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)"));
        Job completed = new Job();
        completed.setId(99);
        completed.setStatus(JobStatus.completed);
        when(jobRepository.findById(99)).thenReturn(Optional.of(completed));
        JwtAuthenticationToken terminal = jwtAuth(Map.of(
                "iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)", "jobId", "99"));

        assertThat(controller.getPin("git.example.com", jobless).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getPin("git.example.com", terminal).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(pins);
    }

    @Test
    void aRejectedJobExecutorServiceTokenCanReadPinsForOnRejectCommands() {
        Job rejected = new Job();
        rejected.setId(77);
        rejected.setStatus(JobStatus.rejected);
        when(jobRepository.findById(77)).thenReturn(Optional.of(rejected));
        when(pins.find("git.example.com")).thenReturn(Optional.of(KEY));
        JwtAuthenticationToken rejectedJobToken = jwtAuth(Map.of(
                "iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)", "jobId", "77"));

        ResponseEntity<InternalSshHostKeyPinController.PinnedHostKey> response =
                controller.getPin("git.example.com", rejectedJobToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().key()).isEqualTo(KEY);
    }
}
