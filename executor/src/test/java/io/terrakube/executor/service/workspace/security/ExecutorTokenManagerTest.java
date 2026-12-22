package io.terrakube.executor.service.workspace.security;

import com.sun.net.httpserver.HttpServer;
import io.terrakube.executor.service.mode.TerraformJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutorTokenManagerTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void registerScrubsJobTokensEnforcesScopeAndClears() {
        ExecutorTokenManager manager = new ExecutorTokenManager(baseUrl, WebClient.builder(), 60);
        long farFuture = Instant.now().plusSeconds(600).getEpochSecond();

        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("42");
        job.setStepId("step-1");
        job.setWorkspaceToken("ws-jwt");
        job.setExecutorServiceToken("svc-jwt");
        job.setExecutorServiceTokenExpiresAtEpochSeconds(farFuture);

        manager.register(job);

        assertThat(job.getWorkspaceToken()).isNull();
        assertThat(job.getExecutorServiceToken()).isNull();
        assertThatThrownBy(() -> manager.getWorkspaceToken("org-1", "ws-1", "42", "other"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(manager.getWorkspaceToken("org-1", "ws-1", "42", "step-1")).isEqualTo("ws-jwt");
        assertThat(manager.getExecutorServiceToken("org-1", "42", "step-1")).isEqualTo("svc-jwt");
        assertThat(manager.getActiveExecutorServiceToken()).isEqualTo("svc-jwt");

        assertThatThrownBy(() -> manager.getWorkspaceToken("org-1", "other-ws", "42", "step-1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.getExecutorServiceToken("org-1", "99", "step-1"))
                .isInstanceOf(IllegalStateException.class);

        manager.clear();
        assertThatThrownBy(manager::getActiveExecutorServiceToken)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void refreshesExpiringServiceTokenOnceAndSendsSingleBearerHeader() {
        AtomicInteger refreshCalls = new AtomicInteger();
        List<Integer> authHeaderCounts = new ArrayList<>();
        long nextExpiry = Instant.now().plusSeconds(600).getEpochSecond();

        server.createContext("/api/v1/internal/tokens/refresh", exchange -> {
            int call = refreshCalls.incrementAndGet();
            authHeaderCounts.add(exchange.getRequestHeaders().get("Authorization").size());
            byte[] body = String.format("{\"token\":\"refreshed-%d\",\"expiresAtEpochSeconds\":%d}", call, nextExpiry)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        ExecutorTokenManager manager = new ExecutorTokenManager(baseUrl, WebClient.builder(), 60);
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("42");
        job.setStepId("step-1");
        job.setWorkspaceToken("ws-jwt");
        job.setExecutorServiceToken("expiring-jwt");
        job.setExecutorServiceTokenExpiresAtEpochSeconds(Instant.now().plusSeconds(10).getEpochSecond());

        manager.register(job);

        assertThat(manager.getExecutorServiceToken("org-1", "42", "step-1")).isEqualTo("refreshed-1");
        // Second call uses cached refreshed token until it nears expiry.
        assertThat(manager.getActiveExecutorServiceToken()).isEqualTo("refreshed-1");
        assertThat(refreshCalls.get()).isEqualTo(1);
        assertThat(authHeaderCounts).containsExactly(1);
    }

    @Test
    void fallsBackToCurrentUnexpiredTokenWhenRefreshReturns401DuringStepCompletion() {
        server.createContext("/api/v1/internal/tokens/refresh", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        ExecutorTokenManager manager = new ExecutorTokenManager(baseUrl, WebClient.builder(), 60);
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("42");
        job.setStepId("step-1");
        job.setWorkspaceToken("ws-jwt");
        job.setExecutorServiceToken("still-valid-jwt");
        job.setExecutorServiceTokenExpiresAtEpochSeconds(Instant.now().plusSeconds(30).getEpochSecond());

        manager.register(job);

        assertThat(manager.getExecutorServiceToken("org-1", "42", "step-1")).isEqualTo("still-valid-jwt");
    }

    @Test
    void rethrowsRefreshFailureWhenCurrentTokenIsAlreadyExpired() {
        server.createContext("/api/v1/internal/tokens/refresh", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        ExecutorTokenManager manager = new ExecutorTokenManager(baseUrl, WebClient.builder(), 60);
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("org-1");
        job.setWorkspaceId("ws-1");
        job.setJobId("42");
        job.setStepId("step-1");
        job.setWorkspaceToken("ws-jwt");
        job.setExecutorServiceToken("already-expired-jwt");
        job.setExecutorServiceTokenExpiresAtEpochSeconds(Instant.now().minusSeconds(5).getEpochSecond());

        manager.register(job);

        assertThatThrownBy(() -> manager.getExecutorServiceToken("org-1", "42", "step-1"))
                .isInstanceOf(RuntimeException.class);
    }
}
