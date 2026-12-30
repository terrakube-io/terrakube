package io.terrakube.api.plugin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.plugin.proxy.ProxyRequestLimiter.Limits;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.workspace.Workspace;

class ProxyRequestLimiterTest {
    private static final ResponseEntity<String> OK = ResponseEntity.ok("ok");
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final AtomicLong clock = new AtomicLong();
    private final Limits workspace = new Limits(4, 120, 12);
    private final Limits principal = new Limits(8, 240, 24);

    @AfterEach
    void clearCaller() {
        SecurityContextHolder.clearContext();
    }

    private void caller(String subject, String email) {
        caller("Terrakube", subject, email);
    }

    private void caller(String issuer, String subject, String email) {
        Jwt jwt = Jwt.withTokenValue(UUID.randomUUID().toString()).header("alg", "none")
                .issuer(issuer).subject(subject).claim("email", email).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private void rejected(ResponseEntity<String> response, String seconds) {
        assertThat(response.getStatusCode().value()).isEqualTo(429);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo(seconds);
    }

    @Test
    @Timeout(12)
    void fourActiveRequestsBlockOnlyTheirWorkspaceEvenAcrossCleanup() throws Exception {
        var limiter = new ProxyRequestLimiter(workspace, principal, clock::get);
        var started = new CountDownLatch(4);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < 4; i++) {
                    executor.submit(() -> limiter.execute(first, () -> {
                        started.countDown();
                        try {
                            finish.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return OK;
                    }));
                }
                assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
                clock.addAndGet(Duration.ofMinutes(2).toNanos());
                caller("other", "other@example.org");
                rejected(limiter.execute(first, () -> OK), "1");
                assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
            } finally {
                finish.countDown();
            }
        }
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
    }

    @Test
    void rotatingPersonalTokensCannotBypassCallerConcurrencyAcrossWorkspaces() {
        var limiter = new ProxyRequestLimiter(workspace, new Limits(1, 60, 2), clock::get);
        caller("first token", "owner@example.org");
        assertThat(limiter.execute(first, () -> {
            caller("another token", "  Owner@EXAMPLE.org ");
            rejected(limiter.execute(second, () -> OK), "1");
            caller("another token", "other@example.org");
            return limiter.execute(second, () -> OK);
        })).isEqualTo(OK);
        caller("first token", "owner@example.org");
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
    }

    @Test
    void externalIdentityIsScopedToIssuerAndSubjectRegardlessOfEmail() {
        var limiter = new ProxyRequestLimiter(workspace, new Limits(1, 10, 1), clock::get);
        caller("https://login.example.org", "one", "same@example.org");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        caller("https://login.example.org", "one", "new@example.org");
        rejected(limiter.execute(second, () -> OK), "6");
        caller("https://login.example.org", "two", "same@example.org");
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
        caller("https://other.example.org", "one", "same@example.org");
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
    }

    @Test
    void atCapacityOnlyExistingKeysAreAdmittedUntilIdleBucketsExpire() {
        var limiter = new ProxyRequestLimiter(workspace, principal, clock::get, 2);
        caller("one", "one@example.org");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        rejected(limiter.execute(second, () -> OK), "60");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        caller("two", "two@example.org");
        rejected(limiter.execute(first, () -> OK), "60");
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
    }

    @Test
    void workspaceBurstRefillsContinuouslyAndRejectionDoesNotChargeCaller() {
        var limiter = new ProxyRequestLimiter(new Limits(4, 30, 2), new Limits(8, 60, 1), clock::get);
        caller("one", "one@example.org");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        caller("two", "two@example.org");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        caller("three", "three@example.org");
        rejected(limiter.execute(first, () -> OK), "2");
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
        clock.addAndGet(Duration.ofMillis(1500).toNanos());
        rejected(limiter.execute(first, () -> OK), "1");
        clock.addAndGet(Duration.ofMillis(500).toNanos());
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
    }

    @Test
    void callerRateIsSharedAcrossWorkspacesAndRejectionDoesNotChargeWorkspace() {
        var limiter = new ProxyRequestLimiter(new Limits(4, 60, 1), new Limits(8, 10, 1), clock::get);
        caller("one", "one@example.org");
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        rejected(limiter.execute(second, () -> OK), "6");
        caller("two", "two@example.org");
        assertThat(limiter.execute(second, () -> OK)).isEqualTo(OK);
    }

    @Test
    void cleanupCannotResetPartiallyRefilledBuckets() {
        var slow = new Limits(1, 1, 3);
        var limiter = new ProxyRequestLimiter(slow, slow, clock::get);
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        }
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        rejected(limiter.execute(first, () -> OK), "60");
    }

    @Test
    void exceptionsReleaseConcurrencyButStillCountAgainstTheRate() {
        var limits = new Limits(1, 60, 2);
        var limiter = new ProxyRequestLimiter(limits, limits, clock::get);
        assertThatThrownBy(() -> limiter.execute(first, () -> {
            throw new IllegalStateException("lookup failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(limiter.execute(first, () -> OK)).isEqualTo(OK);
        rejected(limiter.execute(first, () -> OK), "1");
    }

    @Test
    void rejectionSkipsRepositoryAndOutboundWork() {
        var repo = mock(WorkspaceRepository.class);
        var transport = mock(ProxyTransport.class);
        var transactions = mock(PlatformTransactionManager.class);
        var limiter = new ProxyRequestLimiter(new Limits(1, 60, 1), principal, clock::get);
        var service = new ProxyService(repo, mock(ProxyAccessService.class), mock(VariableRepository.class), mock(GlobalVarRepository.class),
                mock(DestinationUrlValidator.class), new ObjectMapper(), transactions, transport, limiter);
        when(repo.findById(first)).thenReturn(Optional.of(new Workspace()));
        String url = "https://example.invalid/";
        when(transport.forward(HttpMethod.GET, url, new HttpHeaders(), null)).thenReturn(OK);
        var request = new RequestEntity<String>(HttpMethod.GET, URI.create("http://localhost/proxy/v1"));
        assertThat(service.proxyRequest(request, url, null, first)).isEqualTo(OK);
        rejected(service.proxyRequest(request, url, null, first), "1");
        verify(repo, times(1)).findById(first);
        verify(transactions, times(1)).getTransaction(any());
        verify(transport, times(1)).forward(any(), any(), any(), any());
    }

    @Test
    void limitsMustBePositive() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Limits(0, 1, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Limits(1, -1, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Limits(1, 1, 0));
    }
}
