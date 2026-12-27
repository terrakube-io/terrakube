package io.terrakube.executor.configuration;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.step.StepRequest;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import io.terrakube.executor.service.executor.ExecutorHeartbeatClient;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.ssh.SshHostKeyPinClient;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurityImpl;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TerrakubeClientConfigurationTest {

    private HttpServer server;
    private int port;
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();

    @Mock
    private WorkspaceSecurity mockWorkspaceSecurity;

    @BeforeEach
    void setUp() throws IOException {
        lastAuthHeader.set(null);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String response = "{\"data\":[]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/vnd.api+json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        JobContextHolder.clear();
    }

    // GHSA-jh8m-j8wq-fx4j: every request carries a token for the job it is about, never a token of the
    // executor as such.

    @Test
    void securityEnabled_aRequestAboutAJobCarriesTheTokenOfThatJob() {
        when(mockWorkspaceSecurity.generateServiceToken(1, "org-123", "42", null)).thenReturn("token-of-job-42");

        TerrakubeClient client = securedClient();
        try {
            client.getJobById("org-123", "42");
        } catch (Exception ignored) {
        }

        assertEquals("Bearer token-of-job-42", lastAuthHeader.get());
        verify(mockWorkspaceSecurity, times(1)).generateServiceToken(1, "org-123", "42", null);
        verify(mockWorkspaceSecurity, never()).generateAccessToken(anyInt(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void securityEnabled_aRequestThatChangesAStepNamesTheStep() {
        when(mockWorkspaceSecurity.generateServiceToken(1, "org-123", "42", "step-abc")).thenReturn("token-of-the-step");

        TerrakubeClient client = securedClient();
        try {
            client.updateStep(new StepRequest(), "org-123", "42", "step-abc");
        } catch (Exception ignored) {
        }

        assertEquals("Bearer token-of-the-step", lastAuthHeader.get());
    }

    @Test
    void securityEnabled_theJobInThePathWinsOverTheJobTheThreadRuns() {
        JobContextHolder.set(job("org-123", "ws-456", "789", "step-abc"));
        when(mockWorkspaceSecurity.generateServiceToken(1, "org-123", "42", null)).thenReturn("token-of-job-42");

        TerrakubeClient client = securedClient();
        try {
            client.getJobById("org-123", "42");
        } catch (Exception ignored) {
        }

        assertEquals("Bearer token-of-job-42", lastAuthHeader.get());
    }

    @Test
    void securityEnabled_aRequestWithoutAJobInItsPathCarriesTheTokenOfTheRunningJob() {
        JobContextHolder.set(job("org-123", "ws-456", "789", "step-abc"));
        when(mockWorkspaceSecurity.generateServiceToken(1, "org-123", "789", "step-abc")).thenReturn("token-of-job-789");

        TerrakubeClient client = securedClient();
        try {
            client.getWorkspaceById("org-123", "ws-456");
        } catch (Exception ignored) {
        }

        assertEquals("Bearer token-of-job-789", lastAuthHeader.get());
        verify(mockWorkspaceSecurity, never()).generateAccessToken(anyInt(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void securityEnabled_aRequestForNoJobIsNotSent() {
        TerrakubeClient client = securedClient();

        assertThrows(IllegalStateException.class, client::getAllOrganizations);
        assertThrows(IllegalStateException.class, () -> client.getWorkspaceById("org-123", "ws-456"));

        assertNull(lastAuthHeader.get(), "the request must not reach the API");
        verifyNoInteractions(mockWorkspaceSecurity);
    }

    private TerrakubeClient securedClient() {
        RestClientProperties properties = new RestClientProperties();
        properties.setUrl("http://localhost:" + port);
        properties.setEnableSecurity(true);
        return new TerrakubeClientConfiguration().terrakubeClient(properties, mockWorkspaceSecurity, new com.fasterxml.jackson.databind.ObjectMapper());
    }

    private static TerraformJob job(String organizationId, String workspaceId, String jobId, String stepId) {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId(organizationId);
        job.setWorkspaceId(workspaceId);
        job.setJobId(jobId);
        job.setStepId(stepId);
        return job;
    }

    @Test
    void securityDisabled_doesNotSendAuthorizationHeader() {
        RestClientProperties properties = new RestClientProperties();
        properties.setUrl("http://localhost:" + port);
        properties.setEnableSecurity(false);

        TerrakubeClientConfiguration config = new TerrakubeClientConfiguration();
        TerrakubeClient client = config.terrakubeClient(properties, mockWorkspaceSecurity, new com.fasterxml.jackson.databind.ObjectMapper());

        try {
            client.getAllOrganizations();
        } catch (Exception ignored) {
        }

        assertNull(lastAuthHeader.get());
        verifyNoInteractions(mockWorkspaceSecurity);
    }

    @Test
    void realWorkspaceSecurity_theServiceTokenNamesItsJobAndLastsOneMinute() {
        String secret = Base64.getEncoder().encodeToString(RandomStringUtils.secure().nextAlphanumeric(64).getBytes(StandardCharsets.UTF_8));
        RestClientProperties restProperties = new RestClientProperties();
        restProperties.setUrl("http://localhost:" + port);
        WorkspaceSecurity realWorkspaceSecurity = new WorkspaceSecurityImpl(
                restProperties,
                "terrakube-registry.localhost",
                "https://terrakube-api.localhost",
                new InternalSecretLoader(secret, null)
        );

        Instant before = Instant.now();
        String token = realWorkspaceSecurity.generateServiceToken(1, "org-123", "42", "step-abc");

        assertNotNull(token);

        Claims claims = Jwts.parser()
                .setSigningKey(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(secret)))
                .build()
                .parseClaimsJws(token)
                .getBody();

        assertEquals("TerrakubeInternal", claims.getIssuer());
        assertEquals("TerrakubeInternal (EXECUTOR)", claims.getSubject());
        // The workspaceId claim is what makes a token a runner token: the service token never has it
        assertNull(claims.get("workspaceId"), "Service token must NOT contain workspaceId claim");
        assertEquals("42", claims.get("jobId"), "Service token must name its job");
        assertEquals("org-123", claims.get("organizationId"));
        assertEquals("step-abc", claims.get("stepId"));

        Date expiration = claims.getExpiration();
        assertNotNull(expiration);
        long validitySeconds = Duration.between(before, expiration.toInstant()).getSeconds();
        assertTrue(validitySeconds >= 55 && validitySeconds <= 65, "Token must be valid for ~60 seconds (1 minute), was: " + validitySeconds);

        // The organization and the step are optional, the job is not
        Claims jobOnly = Jwts.parser()
                .setSigningKey(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(secret)))
                .build()
                .parseClaimsJws(realWorkspaceSecurity.generateServiceToken(1, null, "42", null))
                .getBody();
        assertEquals("42", jobOnly.get("jobId"));
        assertNull(jobOnly.get("organizationId"));
        assertNull(jobOnly.get("stepId"));
        assertNull(jobOnly.get("workspaceId"));
    }

    @Test
    void realWorkspaceSecurity_thereIsNoServiceTokenWithoutAJob() {
        String secret = Base64.getEncoder().encodeToString(RandomStringUtils.secure().nextAlphanumeric(64).getBytes(StandardCharsets.UTF_8));
        WorkspaceSecurity realWorkspaceSecurity = new WorkspaceSecurityImpl(
                new RestClientProperties(),
                "terrakube-registry.localhost",
                "https://terrakube-api.localhost",
                new InternalSecretLoader(secret, null)
        );

        assertThrows(IllegalArgumentException.class, () -> realWorkspaceSecurity.generateServiceToken(1, "org-123", null, null));
        assertThrows(IllegalArgumentException.class, () -> realWorkspaceSecurity.generateServiceToken(1, "org-123", " ", "step"));
    }

    // The other way round: what is handed to the code of a job is always a runner token. Without a workspace
    // it would be the executor's own token, so it is not minted at all.
    @Test
    void realWorkspaceSecurity_thereIsNoRunnerTokenWithoutAWorkspace() {
        String secret = Base64.getEncoder().encodeToString(RandomStringUtils.secure().nextAlphanumeric(64).getBytes(StandardCharsets.UTF_8));
        WorkspaceSecurity realWorkspaceSecurity = new WorkspaceSecurityImpl(
                new RestClientProperties(),
                "terrakube-registry.localhost",
                "https://terrakube-api.localhost",
                new InternalSecretLoader(secret, null)
        );

        assertThrows(IllegalArgumentException.class, () -> realWorkspaceSecurity.generateAccessToken(5, "org-123", null, "42", "step"));
        assertThrows(IllegalArgumentException.class, () -> realWorkspaceSecurity.generateAccessToken(5, "org-123", " ", "42", "step"));

        Claims runner = Jwts.parser()
                .setSigningKey(Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(secret)))
                .build()
                .parseClaimsJws(realWorkspaceSecurity.generateAccessToken(5, "org-123", "ws-456", "42", "step"))
                .getBody();
        assertEquals("ws-456", runner.get("workspaceId"));
    }

    @Test
    void heartbeatClientAndPinClientDoNotRetryOnServerErrorAndSendScopedTokens() throws IOException {
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer errorServer = HttpServer.create(new InetSocketAddress(0), 0);
        int errorPort = errorServer.getAddress().getPort();
        errorServer.createContext("/", exchange -> {
            requests.incrementAndGet();
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(503, -1);
        });
        errorServer.start();
        try {
            RestClientProperties properties = new RestClientProperties();
            properties.setUrl("http://localhost:" + errorPort);
            properties.setEnableSecurity(true);
            TerrakubeClientConfiguration config = new TerrakubeClientConfiguration();

            when(mockWorkspaceSecurity.generateServiceToken(1, null, "42", null)).thenReturn("hb-token");
            ExecutorHeartbeatClient heartbeatClient = config.executorHeartbeatClient(
                    properties, mockWorkspaceSecurity, new com.fasterxml.jackson.databind.ObjectMapper());
            assertThrows(feign.FeignException.class, () -> heartbeatClient.refreshExecutorHeartbeat("42"));
            assertEquals(1, requests.get(), "heartbeatClient must not retry on 503");
            assertEquals("Bearer hb-token", lastAuthHeader.get());

            JobContextHolder.set(job("org-123", "ws-456", "42", "step-1"));
            when(mockWorkspaceSecurity.generateServiceToken(1, "org-123", "42", "step-1")).thenReturn("pin-token");
            SshHostKeyPinClient pinClient = config.sshHostKeyPinClient(
                    properties, mockWorkspaceSecurity, new com.fasterxml.jackson.databind.ObjectMapper());
            assertThrows(feign.FeignException.class, () -> pinClient.getPin("git.example.com"));
            assertEquals(2, requests.get(), "sshHostKeyPinClient must not retry on 503");
            assertEquals("Bearer pin-token", lastAuthHeader.get());
        } finally {
            errorServer.stop(0);
        }
    }
}
