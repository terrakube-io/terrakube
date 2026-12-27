package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenMintingService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExecutorClaimControllerTest {

    private static final String SECRET = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private final ExecutorBootstrapTokenService bootstrapTokenService = mock(ExecutorBootstrapTokenService.class);
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final StepRepository stepRepository = mock(StepRepository.class);
    private final ExecutorServiceScope executorServiceScope = new ExecutorServiceScope(jobRepository);
    private final InternalTokenMintingService tokenMintingService = new InternalTokenMintingService(SECRET, 5, 360);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExecutorClaimController controller;

    @BeforeEach
    void setUp() {
        controller = new ExecutorClaimController(
                bootstrapTokenService, executorServiceScope, jobRepository, stepRepository, tokenMintingService, objectMapper);
    }

    @Test
    void claimVerifiesActiveJobAndStepAndMintsFreshTokens() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pubKeyB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        UUID orgId = UUID.randomUUID();
        UUID wsId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();

        Organization org = new Organization();
        org.setId(orgId);
        Job job = new Job();
        job.setId(42);
        job.setStatus(JobStatus.queue);
        job.setOrganization(org);
        var workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setId(wsId);
        job.setWorkspace(workspace);
        Step step = new Step();
        step.setId(stepId);
        step.setStatus(JobStatus.pending);
        step.setJob(job);

        when(jobRepository.findById(42)).thenReturn(Optional.of(job));
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(step));

        ExecutorContext staged = ExecutorContext.builder()
                .organizationId(orgId.toString())
                .workspaceId(wsId.toString())
                .jobId("42")
                .stepId(stepId.toString())
                .build();
        String contextJson = objectMapper.writeValueAsString(staged);
        when(bootstrapTokenService.consumeJson("tkb_valid_token")).thenReturn(Optional.of(contextJson));

        ResponseEntity<EnvelopeCrypto.EncryptedEnvelope> response = controller.claim(
                new ExecutorClaimController.ClaimRequest("tkb_valid_token", pubKeyB64));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        String decrypted = EnvelopeCrypto.decrypt(response.getBody(), kp.getPrivate());
        ExecutorContext claimed = objectMapper.readValue(decrypted, ExecutorContext.class);
        assertThat(claimed.getWorkspaceToken()).isNotBlank();
        assertThat(claimed.getExecutorServiceToken()).isNotBlank();
        assertThat(claimed.getExecutorServiceTokenExpiresAtEpochSeconds()).isGreaterThan(Instant.now().getEpochSecond());
    }

    @Test
    void claimRejectsCancelledOrInactiveJobsAndAllowsRejectedOnRejectHooks() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pubKeyB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        UUID orgId = UUID.randomUUID();
        UUID wsId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();

        Organization org = new Organization();
        org.setId(orgId);
        Job job = new Job();
        job.setId(42);
        job.setStatus(JobStatus.cancelled);
        job.setOrganization(org);
        var workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setId(wsId);
        job.setWorkspace(workspace);
        Step step = new Step();
        step.setId(stepId);
        step.setStatus(JobStatus.failed);
        step.setJob(job);

        when(jobRepository.findById(42)).thenReturn(Optional.of(job));
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(step));

        ExecutorContext staged = ExecutorContext.builder()
                .organizationId(orgId.toString())
                .workspaceId(wsId.toString())
                .jobId("42")
                .stepId(stepId.toString())
                .build();
        when(bootstrapTokenService.consumeJson("tkb_cancelled")).thenReturn(Optional.of(objectMapper.writeValueAsString(staged)));

        assertThat(controller.claim(new ExecutorClaimController.ClaimRequest("tkb_cancelled", pubKeyB64)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // Approval onReject hooks run while Job is rejected even though the approval step is already marked failed
        job.setStatus(JobStatus.rejected);
        when(bootstrapTokenService.consumeJson("tkb_rejected")).thenReturn(Optional.of(objectMapper.writeValueAsString(staged)));
        assertThat(controller.claim(new ExecutorClaimController.ClaimRequest("tkb_rejected", pubKeyB64)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void claimReturns401OnMissingOrReplayedTokenAnd400OnWeakKey() throws Exception {
        KeyPairGenerator rsa2048 = KeyPairGenerator.getInstance("RSA");
        rsa2048.initialize(2048);
        String validPub = Base64.getEncoder().encodeToString(rsa2048.generateKeyPair().getPublic().getEncoded());

        when(bootstrapTokenService.consumeJson("tkb_replayed")).thenReturn(Optional.empty());
        assertThat(controller.claim(new ExecutorClaimController.ClaimRequest("tkb_replayed", validPub)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        KeyPairGenerator rsa1024 = KeyPairGenerator.getInstance("RSA");
        rsa1024.initialize(1024);
        String weakPub = Base64.getEncoder().encodeToString(rsa1024.generateKeyPair().getPublic().getEncoded());

        assertThatThrownBy(() -> controller.claim(new ExecutorClaimController.ClaimRequest("tkb_valid", weakPub)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void refreshTokenIssuesNewExecutorServiceTokenWhenJobAndStepAreActive() {
        UUID wsId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        Organization org = new Organization();
        org.setId(orgId);
        Job job = new Job();
        job.setId(42);
        job.setStatus(JobStatus.running);
        job.setOrganization(org);
        var workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setId(wsId);
        job.setWorkspace(workspace);
        Step step = new Step();
        step.setId(stepId);
        step.setStatus(JobStatus.running);
        step.setJob(job);

        when(jobRepository.findById(42)).thenReturn(Optional.of(job));
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(step));

        JwtAuthenticationToken auth = jwtAuth(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "organizationId", orgId.toString(),
                "jobId", "42",
                "executorPurpose", "service", "executionDeadline", Instant.now().plusSeconds(400).getEpochSecond(),
                "stepId", stepId.toString()));

        var reader = controller.runnerToken(auth, "remote-state-read");
        assertThat(reader.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reader.getBody().token()).isNotBlank();
        ResponseEntity<ExecutorClaimController.TokenRefreshResponse> response = controller.refreshToken(auth);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getBody().token()).isNotBlank();
        assertThat(response.getBody().expiresAtEpochSeconds()).isGreaterThan(Instant.now().getEpochSecond());
    }

    @Test
    void refreshTokenRejectsTerminalJobTerminalStepAndNonServiceTokens() {
        UUID orgId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        Organization org = new Organization();
        org.setId(orgId);
        Job job = new Job();
        job.setId(42);
        job.setStatus(JobStatus.completed);
        job.setOrganization(org);

        when(jobRepository.findById(42)).thenReturn(Optional.of(job));

        JwtAuthenticationToken serviceAuth = jwtAuth(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "organizationId", orgId.toString(),
                "jobId", "42",
                "executorPurpose", "service", "executionDeadline", Instant.now().plusSeconds(400).getEpochSecond(),
                "stepId", stepId.toString()));

        assertThat(controller.runnerToken(serviceAuth, "remote-state-read").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.refreshToken(serviceAuth).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        job.setStatus(JobStatus.running);
        Step terminalStep = new Step();
        terminalStep.setId(stepId);
        terminalStep.setStatus(JobStatus.completed);
        when(stepRepository.findById(stepId)).thenReturn(Optional.of(terminalStep));

        assertThat(controller.runnerToken(serviceAuth, "remote-state-read").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.refreshToken(serviceAuth).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        JwtAuthenticationToken runnerAuth = jwtAuth(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "workspaceId", UUID.randomUUID().toString(),
                "jobId", "42",
                "executorPurpose", "service", "executionDeadline", Instant.now().plusSeconds(400).getEpochSecond(),
                "stepId", stepId.toString()));
        assertThat(controller.refreshToken(runnerAuth).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.refreshToken(null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void noRenewalForRejectedOrUnboundSteps() {
        Job job = new Job();
        job.setId(42);
        job.setOrganization(new Organization());
        job.setStatus(JobStatus.rejected);
        when(jobRepository.findById(42)).thenReturn(Optional.of(job));
        var auth = jwtAuth(Map.of("iss", "TerrakubeInternal", "sub", "TerrakubeInternal (EXECUTOR)",
                "jobId", "42", "stepId", UUID.randomUUID().toString(), "executorPurpose", "service",
                "executionDeadline", Instant.now().plusSeconds(300).getEpochSecond()));
        assertThat(controller.refreshToken(auth).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        job.setStatus(JobStatus.running);
        assertThat(controller.refreshToken(auth).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private static JwtAuthenticationToken jwtAuth(Map<String, Object> claims) {
        return new JwtAuthenticationToken(new Jwt(
                "token", Instant.now(), Instant.now().plusSeconds(300), Map.of("alg", "HS256"), claims));
    }
}
