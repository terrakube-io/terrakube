package io.terrakube.api.plugin.vcs.provider.github;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quartz.SchedulerException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.terrakube.api.plugin.scheduler.ScheduleGitHubAppTokenService;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.repository.GitHubAppTokenRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.GitHubAppToken;
import io.terrakube.api.rs.vcs.Vcs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class GitHubTokenServiceTest {

    private static final String OWNER = "testowner";
    private static final String REPO = "testrepo";
    private static final String INSTALLATION_ID = "98765";
    private static final String APP_ID = "app-client-id";

    private GitHubAppTokenRepository gitHubAppTokenRepository;
    private VcsRepository vcsRepository;
    private ScheduleGitHubAppTokenService scheduleGitHubAppTokenService;
    private GitHubTokenService subject;

    private HttpServer httpServer;
    private String privateKeyPem;
    private AtomicInteger accessTokenHits;
    private AtomicInteger installationHits;
    private AtomicReference<String> lastAccessTokenRequestBody;
    private String tokenToReturn;
    private String expiresAtToReturn;
    private boolean includeExpiresAt;

    @BeforeEach
    public void setup() throws Exception {
        gitHubAppTokenRepository = mock(GitHubAppTokenRepository.class);
        vcsRepository = mock(VcsRepository.class);
        scheduleGitHubAppTokenService = mock(ScheduleGitHubAppTokenService.class);

        subject = new GitHubTokenService();
        subject.objectMapper = new ObjectMapper();
        subject.gitHubAppTokenRepository = gitHubAppTokenRepository;
        subject.vcsRepository = vcsRepository;
        subject.scheduleGitHubAppTokenService = scheduleGitHubAppTokenService;

        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048);
        KeyPair keyPair = keyPairGenerator.generateKeyPair();
        privateKeyPem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";

        accessTokenHits = new AtomicInteger(0);
        installationHits = new AtomicInteger(0);
        lastAccessTokenRequestBody = new AtomicReference<>();
        tokenToReturn = "ghs_refreshed-token";
        expiresAtToReturn = Instant.now().plus(1, ChronoUnit.HOURS).toString();
        includeExpiresAt = true;

        httpServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        httpServer.createContext("/repos/" + OWNER + "/" + REPO + "/installation", exchange -> {
            installationHits.incrementAndGet();
            writeJson(exchange, 200, "{\"id\":\"" + INSTALLATION_ID + "\"}");
        });
        httpServer.createContext("/app/installations/" + INSTALLATION_ID + "/access_tokens", exchange -> {
            accessTokenHits.incrementAndGet();
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            lastAccessTokenRequestBody.set(new String(requestBytes, StandardCharsets.UTF_8));
            String body = includeExpiresAt
                    ? "{\"token\":\"" + tokenToReturn + "\",\"expires_at\":\"" + expiresAtToReturn + "\"}"
                    : "{\"token\":\"" + tokenToReturn + "\"}";
            writeJson(exchange, 201, body);
        });
        httpServer.start();
    }

    @AfterEach
    public void tearDown() {
        httpServer.stop(0);
        subject.closeHttpClient();
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    // Reconfigures the installation-lookup endpoint (the exact call site issue #3665 is about)
    // to return an arbitrary status/headers/body, for the classification tests below.
    private void stubInstallationLookup(int status, Map<String, List<String>> headers, String body) {
        httpServer.removeContext("/repos/" + OWNER + "/" + REPO + "/installation");
        httpServer.createContext("/repos/" + OWNER + "/" + REPO + "/installation", exchange -> {
            installationHits.incrementAndGet();
            headers.forEach((name, values) -> values.forEach(value -> exchange.getResponseHeaders().add(name, value)));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    @Test
    void sameAppAndOwnerOnTwoConnectionsRequireIndependentTokens() throws Exception {
        Vcs first = createVcs();
        Vcs second = createVcs();
        GitHubAppToken cached = createCachedToken(Instant.now().plusSeconds(1800));
        cached.setVcsId(first.getId());
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(first.getId(), APP_ID, OWNER)).thenReturn(cached);
        when(gitHubAppTokenRepository.insertToken(any(GitHubAppToken.class))).thenAnswer(call -> {
            GitHubAppToken row = call.getArgument(0);
            row.setId(UUID.randomUUID());
            return row;
        });

        assertEquals(cached.getToken(), subject.getAccessToken(first, new String[] { OWNER, REPO }));
        GitHubAppToken issued = subject.getGitHubAppToken(second, new String[] { "TestOwner", REPO });
        assertEquals(second.getId(), issued.getVcsId());
        assertEquals(OWNER, issued.getOwner());
        assertEquals(tokenToReturn, issued.getToken());
        verify(scheduleGitHubAppTokenService).createTask(3300, issued.getId().toString());
        assertEquals(1, installationHits.get());
        assertEquals(1, accessTokenHits.get());
        verify(gitHubAppTokenRepository).findByVcsIdAndAppIdAndOwner(second.getId(), APP_ID, OWNER);
    }

    @Test
    void concurrentInsertReusesTheWinnerWithoutSchedulingAnotherRefresh() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken winner = createCachedToken(Instant.now().plusSeconds(1800));
        winner.setVcsId(vcs.getId());
        when(gitHubAppTokenRepository.insertToken(any()))
                .thenThrow(new DataIntegrityViolationException("duplicate"));
        when(gitHubAppTokenRepository.findAfterConcurrentInsert(vcs.getId(), APP_ID, OWNER)).thenReturn(winner);

        assertEquals(winner, subject.getGitHubAppToken(vcs, new String[] { "TestOwner", REPO }));
        verify(gitHubAppTokenRepository).findByVcsIdAndAppIdAndOwner(vcs.getId(), APP_ID, OWNER);
        verifyNoInteractions(scheduleGitHubAppTokenService);
    }

    @Test
    void failedInsertWithoutAScopedWinnerDoesNotReturnAnUncachedToken() {
        Vcs vcs = createVcs();
        when(gitHubAppTokenRepository.insertToken(any()))
                .thenThrow(new DataIntegrityViolationException("failed insert"));

        VcsTokenAcquisitionException failure = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));
        assertTrue(failure.isRetryable());
        verify(gitHubAppTokenRepository).findAfterConcurrentInsert(vcs.getId(), APP_ID, OWNER);
        verifyNoInteractions(scheduleGitHubAppTokenService);
    }

    @Test
    void unexpectedInstallationStatusIsNeverPersisted() {
        stubInstallationLookup(202, Map.of(), "{\"id\":\"" + INSTALLATION_ID + "\"}");
        assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(createVcs(), new String[] { OWNER, REPO }));
        assertEquals(0, accessTokenHits.get());
        verify(gitHubAppTokenRepository, never()).insertToken(any());
        verifyNoInteractions(scheduleGitHubAppTokenService);
    }

    @Test
    void emptyTokenIsNeverPersisted() {
        tokenToReturn = "";
        assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(createVcs(), new String[] { OWNER, REPO }));
        verify(gitHubAppTokenRepository, never()).insertToken(any());
        verifyNoInteractions(scheduleGitHubAppTokenService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void refreshRetiresRowsWithMissingPrivateKeys(String privateKey) throws Exception {
        Vcs vcs = createVcs();
        vcs.setPrivateKey(privateKey);
        GitHubAppToken row = createCachedToken(Instant.now());
        row.setVcsId(vcs.getId());
        when(vcsRepository.findById(vcs.getId())).thenReturn(Optional.of(vcs));

        assertNull(subject.refreshAccessToken(row));
        verify(gitHubAppTokenRepository).delete(row);
        verify(scheduleGitHubAppTokenService).deleteTask(row.getId().toString());
        assertEquals(0, accessTokenHits.get());
    }

    @Test
    void scopedLookupCannotBorrowAnotherConnectionsInstallation() throws Exception {
        Vcs first = createVcs();
        Vcs second = createVcs();
        GitHubAppToken cached = createCachedToken(Instant.now().plusSeconds(1800));
        cached.setVcsId(first.getId());
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(first.getId(), APP_ID, OWNER)).thenReturn(cached);
        subject.getReadOnlyRepositoryAccessToken(first, new String[] { "TestOwner", REPO });
        assertEquals(0, installationHits.get());
        subject.getReadOnlyRepositoryAccessToken(second, new String[] { OWNER, REPO });
        verify(gitHubAppTokenRepository).findByVcsIdAndAppIdAndOwner(second.getId(), APP_ID, OWNER);
        assertEquals(1, installationHits.get());
    }

    @Test
    void refreshDiscardsRowsWhenTheConnectionHasChangedApp() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken row = createCachedToken(Instant.now());
        row.setVcsId(vcs.getId());
        vcs.setClientId("replacement");
        when(vcsRepository.findById(vcs.getId())).thenReturn(Optional.of(vcs));
        assertNull(subject.refreshAccessToken(row));
        verify(gitHubAppTokenRepository).delete(row);
        verify(scheduleGitHubAppTokenService).deleteTask(row.getId().toString());
        assertEquals(0, accessTokenHits.get());
    }

    private Vcs createVcs() {
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(VcsConnectionType.STANDALONE);
        vcs.setClientId(APP_ID);
        vcs.setPrivateKey(privateKeyPem);
        vcs.setApiUrl("http://localhost:" + httpServer.getAddress().getPort());
        return vcs;
    }

    private GitHubAppToken createCachedToken(Instant expiresAt) {
        GitHubAppToken token = new GitHubAppToken();
        token.setId(UUID.randomUUID());
        token.setVcsId(UUID.randomUUID());
        token.setAppId(APP_ID);
        token.setOwner(OWNER);
        token.setInstallationId(INSTALLATION_ID);
        token.setToken("ghs_stale-token");
        token.setExpiresAt(expiresAt);
        return token;
    }

    // Issue 1: cached token past expiry must be treated as a miss and refreshed in place,
    // not served as-is.
    @Test
    public void getGitHubAppToken_expiredCachedToken_refetchesAndUpdatesInPlace() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken cached = createCachedToken(Instant.now().minus(5, ChronoUnit.MINUTES));

        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);
        when(gitHubAppTokenRepository.save(any(GitHubAppToken.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        GitHubAppToken result = subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, result.getToken());
        assertEquals(cached.getId(), result.getId(), "must update the existing row, not create a new one");
        assertEquals(0, installationHits.get(), "should not re-discover the installation, it is already known");
        assertEquals(1, accessTokenHits.get());
        verify(gitHubAppTokenRepository, times(1)).save(any(GitHubAppToken.class));
    }

    // A token with no expiry recorded (e.g. rows created before this fix shipped) must be
    // treated the same as expired, so it self-heals on the next read instead of being served forever.
    @Test
    public void getGitHubAppToken_missingExpiry_treatedAsExpired() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken cached = createCachedToken(null);

        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);
        when(gitHubAppTokenRepository.save(any(GitHubAppToken.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        GitHubAppToken result = subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, result.getToken());
        assertEquals(1, accessTokenHits.get());
    }

    @Test
    public void getGitHubAppToken_validCachedToken_isServedWithoutAnyHttpCall() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken cached = createCachedToken(Instant.now().plus(30, ChronoUnit.MINUTES));

        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        GitHubAppToken result = subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO });

        assertEquals("ghs_stale-token", result.getToken());
        assertEquals(0, accessTokenHits.get());
        assertEquals(0, installationHits.get());
        verify(gitHubAppTokenRepository, never()).save(any(GitHubAppToken.class));
    }

    // Issue 2: if the Vcs backing a cached token has been deleted (or recreated with a
    // different row), refreshAccessToken must not NPE - it should clean up the orphaned
    // row and its refresh schedule instead of leaving a stale token behind forever.
    @Test
    public void refreshAccessToken_noMatchingVcs_deletesOrphanedTokenAndSchedule() throws Exception {
        GitHubAppToken orphaned = createCachedToken(Instant.now().minus(1, ChronoUnit.HOURS));
        when(vcsRepository.findById(orphaned.getVcsId())).thenReturn(Optional.empty());

        String result = subject.refreshAccessToken(orphaned);

        assertNull(result);
        verify(scheduleGitHubAppTokenService, times(1)).deleteTask(orphaned.getId().toString());
        verify(gitHubAppTokenRepository, times(1)).delete(orphaned);
        assertEquals(0, accessTokenHits.get());
    }

    @Test
    public void refreshAccessToken_schedulerFailureDuringCleanup_stillDeletesOrphanedRow() throws Exception {
        GitHubAppToken orphaned = createCachedToken(Instant.now().minus(1, ChronoUnit.HOURS));
        when(vcsRepository.findById(orphaned.getVcsId())).thenReturn(Optional.empty());
        doAnswer(invocation -> {
            throw new SchedulerException("boom");
        }).when(scheduleGitHubAppTokenService).deleteTask(orphaned.getId().toString());

        String result = subject.refreshAccessToken(orphaned);

        assertNull(result);
        verify(gitHubAppTokenRepository, times(1)).delete(orphaned);
    }

    // Repository discovery calls getInstallationToken directly, without ever caching or
    // checking expiry - a response with no expires_at (or a caller/mock that omits it) must
    // not blow up the whole call with a DateTimeParseException.
    @Test
    public void getInstallationToken_missingExpiresAt_doesNotThrow() throws Exception {
        Vcs vcs = createVcs();
        includeExpiresAt = false;
        String jws = subject.generateAppJwt(vcs);

        String result = subject.getInstallationToken(INSTALLATION_ID, vcs.getApiUrl(), jws, OWNER);

        assertEquals(tokenToReturn, result);
        assertEquals(1, accessTokenHits.get());
    }

    @Test
    public void refreshAccessToken_matchingVcs_returnsRefreshedTokenAndSetsExpiry() throws Exception {
        Vcs vcs = createVcs();
        GitHubAppToken existing = createCachedToken(Instant.now().minus(1, ChronoUnit.HOURS));
        existing.setVcsId(vcs.getId());
        when(vcsRepository.findById(vcs.getId())).thenReturn(Optional.of(vcs));

        String result = subject.refreshAccessToken(existing);

        assertEquals(tokenToReturn, result);
        assertNotNull(existing.getExpiresAt());
        assertEquals(1, accessTokenHits.get());
    }

    // --- Issue #3665 classification tests: the installation-lookup endpoint is exactly the
    // call site whose unchecked HttpClientErrorException used to escape uncaught. ---

    @Test
    public void installationLookup_404_isTerminalAndAmbiguous() {
        stubInstallationLookup(404, Map.of(), "{\"message\":\"Not Found\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertFalse(e.isRetryable());
        assertTrue(e.getMessage().contains(OWNER));
        assertTrue(e.getMessage().contains("not installed"));
        assertTrue(e.getMessage().contains("repository selection does not include"));
        assertFalse(e.getMessage().contains(privateKeyPem));
    }

    @Test
    public void installationLookup_401_isTerminal() {
        stubInstallationLookup(401, Map.of(), "{\"message\":\"Bad credentials\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertFalse(e.isRetryable());
    }

    @Test
    public void installationLookup_403WithRetryAfter_isRetryableWithHint() {
        stubInstallationLookup(403, Map.of("Retry-After", List.of("30")), "{\"message\":\"rate limited\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertTrue(e.isRetryable());
        assertEquals(Duration.ofSeconds(30), e.getRetryAfter());
    }

    @Test
    public void installationLookup_403WithRateLimitRemainingZero_isRetryableUsingRateLimitReset() {
        long resetEpochSeconds = Instant.now().plus(90, ChronoUnit.SECONDS).getEpochSecond();
        stubInstallationLookup(403,
                Map.of("X-RateLimit-Remaining", List.of("0"), "X-RateLimit-Reset", List.of(String.valueOf(resetEpochSeconds))),
                "{\"message\":\"rate limited\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertTrue(e.isRetryable());
        assertNotNull(e.getRetryAfter());
        assertTrue(e.getRetryAfter().getSeconds() > 0 && e.getRetryAfter().getSeconds() <= 90);
    }

    @Test
    public void installationLookup_403WithNoRateLimitSignal_isTerminal() {
        stubInstallationLookup(403, Map.of(), "{\"message\":\"Resource not accessible by integration\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertFalse(e.isRetryable());
        assertTrue(e.getMessage().contains("permissions"));
    }

    @Test
    public void installationLookup_429WithRetryAfter_isRetryableWithHint() {
        stubInstallationLookup(429, Map.of("Retry-After", List.of("15")), "{\"message\":\"rate limited\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertTrue(e.isRetryable());
        assertEquals(Duration.ofSeconds(15), e.getRetryAfter());
    }

    @Test
    public void installationLookup_500_isRetryableWithNoHint() {
        stubInstallationLookup(500, Map.of(), "{\"message\":\"Internal Server Error\"}");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertTrue(e.isRetryable());
        assertNull(e.getRetryAfter());
    }

    @Test
    public void installationLookup_emptyErrorBody_doesNotThrowNpe() {
        stubInstallationLookup(500, Map.of(), "");
        Vcs vcs = createVcs();

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertNotNull(e.getMessage());
    }

    @Test
    public void installationLookup_networkFailure_isRetryable() {
        Vcs vcs = createVcs();
        // Port 1 is a privileged, never-listening port - connection refused every time,
        // simulating a network-level failure (no HTTP response at all) rather than an HTTP error.
        vcs.setApiUrl("http://localhost:1");

        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getGitHubAppToken(vcs, new String[] { OWNER, REPO }));

        assertTrue(e.isRetryable());
    }

    private static final String[] PROXY_PROPERTIES = {
            "http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "http.nonProxyHosts" };

    // Sets the proxy properties in PROXY_PROPERTIES order (null clears one), runs the check and
    // restores what was there before.
    private static void withProxyProperties(String[] values, Runnable check) {
        String[] previous = new String[PROXY_PROPERTIES.length];
        try {
            for (int i = 0; i < PROXY_PROPERTIES.length; i++) {
                previous[i] = System.getProperty(PROXY_PROPERTIES[i]);
                setOrClear(PROXY_PROPERTIES[i], i < values.length ? values[i] : null);
            }
            check.run();
        } finally {
            for (int i = 0; i < PROXY_PROPERTIES.length; i++) {
                setOrClear(PROXY_PROPERTIES[i], previous[i]);
            }
        }
    }

    private static void setOrClear(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static Proxy selectFor(String url) {
        List<Proxy> proxies = new GitHubTokenService.GitHubProxySelector().select(URI.create(url));
        assertEquals(1, proxies.size());
        return proxies.get(0);
    }

    private static void assertProxy(String host, int port, Proxy proxy) {
        assertEquals(Proxy.Type.HTTP, proxy.type());
        InetSocketAddress address = (InetSocketAddress) proxy.address();
        assertEquals(host, address.getHostString());
        assertEquals(port, address.getPort());
        // Resolved when each connection opens, so a proxy whose IP changes keeps working.
        assertTrue(address.isUnresolved());
    }

    @Test
    void httpProxyHostIsUsedForHttpsUrlsWhenNoHttpsProxyIsSet() {
        withProxyProperties(new String[] { "proxy.example.internal", "3128" }, () -> {
            assertProxy("proxy.example.internal", 3128, selectFor("https://api.github.com/app/installations"));
            assertProxy("proxy.example.internal", 3128, selectFor("http://ghe.example.com/api/v3"));
        });
    }

    @Test
    void anEmptyHttpsProxyHostCountsAsUnset() {
        withProxyProperties(new String[] { "proxy.example.internal", "3128", "", "" },
                () -> assertProxy("proxy.example.internal", 3128, selectFor("https://api.github.com/")));
    }

    @Test
    void httpsProxyHostWinsForHttpsUrls() {
        withProxyProperties(new String[] { "http-proxy.internal", "3128", "https-proxy.internal", "8443" }, () -> {
            assertProxy("https-proxy.internal", 8443, selectFor("https://api.github.com/"));
            assertProxy("http-proxy.internal", 3128, selectFor("http://ghe.example.com/"));
        });
    }

    @Test
    void nonProxyHostsAreReachedDirectly() {
        withProxyProperties(new String[] { "proxy.example.internal", "3128", null, null, "*.example.com" }, () -> {
            assertEquals(Proxy.NO_PROXY, selectFor("https://ghe.example.com/api/v3"));
            assertProxy("proxy.example.internal", 3128, selectFor("https://api.github.com/"));
        });
        withProxyProperties(new String[] { "proxy.example.internal", "3128", "https-proxy.internal", "8443",
                "*.example.com" }, () -> assertEquals(Proxy.NO_PROXY, selectFor("https://ghe.example.com/")));
    }

    @Test
    void anUnusableProxyPortUsesTheJdkDefaultPort() {
        for (String port : new String[] { null, "", "not-a-port", "0", "70000", "-1" }) {
            withProxyProperties(new String[] { "proxy.example.internal", port }, () -> {
                assertProxy("proxy.example.internal", 80, selectFor("https://api.github.com/"));
                assertProxy("proxy.example.internal", 80, selectFor("http://ghe.example.com/"));
            });
            withProxyProperties(new String[] { null, null, "https-proxy.internal", port },
                    () -> assertProxy("https-proxy.internal", 443, selectFor("https://api.github.com/")));
        }
    }

    @Test
    void proxySettingsAreReadOnEveryRequest() {
        withProxyProperties(new String[0], () -> {
            GitHubTokenService.GitHubProxySelector selector = new GitHubTokenService.GitHubProxySelector();
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://api.github.com/")));
            System.setProperty("http.proxyHost", "proxy.example.internal");
            System.setProperty("http.proxyPort", "3128");
            assertProxy("proxy.example.internal", 3128, selector.select(URI.create("https://api.github.com/")).get(0));
        });
    }

    @Test
    void noProxyHostMeansNoProxy() {
        withProxyProperties(new String[] { null, "3128" },
                () -> assertEquals(Proxy.NO_PROXY, selectFor("https://api.github.com/")));
    }

    @Test
    void theServiceReachesGitHubThroughTheProxySelector() {
        assertInstanceOf(GitHubTokenService.GitHubProxySelector.class, subject.httpClient().proxy().orElseThrow());
    }

    @Test
    void closingTheServiceShutsDownItsHttpClient() throws InterruptedException {
        GitHubTokenService service = new GitHubTokenService();

        service.closeHttpClient();

        assertTrue(service.httpClient().awaitTermination(Duration.ofSeconds(5)));
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_requestsScopedToken_withCachedInstallationId() throws Exception {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        Vcs vcs = createVcs();
        String token = subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, token);
        assertEquals(0, installationHits.get(), "Should reuse cached installation id without HTTP lookup");
        assertEquals(1, accessTokenHits.get());
        assertNotNull(lastAccessTokenRequestBody.get());
        assertTrue(lastAccessTokenRequestBody.get().contains("\"repositories\":[\"" + REPO + "\"]"));
        assertTrue(lastAccessTokenRequestBody.get().contains("\"contents\":\"read\""));
        verify(gitHubAppTokenRepository, never()).save(any());
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_fetchesInstallationIdWhenNotCached_andStripsGitSuffix() throws Exception {
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(null);

        Vcs vcs = createVcs();
        String token = subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO + ".git" });

        assertEquals(tokenToReturn, token);
        assertEquals(1, installationHits.get(), "Should fetch installation id from GitHub when not cached");
        assertEquals(1, accessTokenHits.get());
        assertNotNull(lastAccessTokenRequestBody.get());
        assertTrue(lastAccessTokenRequestBody.get().contains("\"repositories\":[\"" + REPO + "\"]"), "Should strip .git suffix");
        assertFalse(lastAccessTokenRequestBody.get().contains(".git"));
        assertTrue(lastAccessTokenRequestBody.get().contains("\"contents\":\"read\""));
        verify(gitHubAppTokenRepository, never()).save(any());
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_invalidOwnerAndRepo_throwsException() {
        Vcs vcs = createVcs();
        assertThrows(IllegalArgumentException.class,
                () -> subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER }));
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_whenScopeToSingleRepoFalse_omitsRepositoriesAndUsesWildcardCacheKey() throws Exception {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        Map<String, Object> redisStore = new ConcurrentHashMap<>();
        configureEncryptedRedisCache(redisStore);
        subject.scopeToSingleRepo = false;

        Vcs vcs = createVcs();
        String token = subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, token);
        assertNotNull(lastAccessTokenRequestBody.get());
        assertFalse(lastAccessTokenRequestBody.get().contains("\"repositories\""),
                "Should omit repositories restriction when scopeToSingleRepo=false");
        assertTrue(lastAccessTokenRequestBody.get().contains("\"contents\":\"read\""));
        String expectedKey = GitHubTokenService.SCOPED_TOKEN_REDIS_PREFIX + vcs.getId() + ":" + APP_ID + ":" + INSTALLATION_ID + ":" + OWNER + ":*";
        assertTrue(redisStore.containsKey(expectedKey), "Should cache under wildcard scope key");
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_cachesEncryptedTokenInRedisAcrossCallsAndIsolatesByVcsId() throws Exception {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        Map<String, Object> redisStore = new ConcurrentHashMap<>();
        EncryptionService encryptionService = configureEncryptedRedisCache(redisStore);

        Vcs vcs1 = createVcs();
        String first = subject.getReadOnlyRepositoryAccessToken(vcs1, new String[] { OWNER, REPO });
        String second = subject.getReadOnlyRepositoryAccessToken(vcs1, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, first);
        assertEquals(tokenToReturn, second);
        assertEquals(1, accessTokenHits.get(), "Second call for same VCS must reuse encrypted Redis cache");

        String expectedKeyVcs1 = GitHubTokenService.SCOPED_TOKEN_REDIS_PREFIX + vcs1.getId() + ":" + APP_ID + ":" + INSTALLATION_ID + ":" + OWNER + ":" + REPO;
        Object storedValue = redisStore.get(expectedKeyVcs1);
        assertNotNull(storedValue);
        assertFalse(storedValue.toString().contains(tokenToReturn), "Token must be encrypted in Redis, never plaintext");
        assertEquals(tokenToReturn, encryptionService.decrypt(storedValue.toString()));

        // Different Vcs ID (another organization) must never share the cached token
        Vcs vcs2 = createVcs();
        String otherOrgToken = subject.getReadOnlyRepositoryAccessToken(vcs2, new String[] { OWNER, REPO });
        assertEquals(tokenToReturn, otherOrgToken);
        assertEquals(2, accessTokenHits.get(), "Different Vcs ID must mint its own scoped token");
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_doesNotCacheTokenWithinTenMinuteExpiryBuffer() throws Exception {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        Map<String, Object> redisStore = new ConcurrentHashMap<>();
        configureEncryptedRedisCache(redisStore);
        expiresAtToReturn = Instant.now().plus(5, ChronoUnit.MINUTES).toString();

        Vcs vcs = createVcs();
        subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO });
        subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO });

        assertTrue(redisStore.isEmpty(), "Token expiring within 10-minute safety buffer must not be cached");
        assertEquals(2, accessTokenHits.get(), "Should mint fresh token when previous token is within expiry buffer");
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_fallsBackToDirectMintWhenRedisThrows() throws Exception {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        @SuppressWarnings("unchecked")
        RedisTemplate<String, Object> failingRedis = mock(RedisTemplate.class);
        when(failingRedis.opsForValue()).thenThrow(new RuntimeException("Redis unreachable"));
        EncryptionService encryptionService = new EncryptionService();
        ReflectionTestUtils.setField(encryptionService, "internalToken", "test-internal-secret-for-github-cache");
        subject.redisTemplate = failingRedis;
        subject.encryptionService = encryptionService;

        Vcs vcs = createVcs();
        String token = subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO });

        assertEquals(tokenToReturn, token);
        assertEquals(1, accessTokenHits.get());
    }

    @Test
    public void getReadOnlyRepositoryAccessToken_whenInstallationCannotAccessRepo_throwsNonRetryableAndDoesNotCache() {
        GitHubAppToken cached = new GitHubAppToken();
        cached.setInstallationId(INSTALLATION_ID);
        cached.setOwner(OWNER);
        when(gitHubAppTokenRepository.findByVcsIdAndAppIdAndOwner(any(UUID.class), eq(APP_ID), eq(OWNER))).thenReturn(cached);

        httpServer.removeContext("/app/installations/" + INSTALLATION_ID + "/access_tokens");
        httpServer.createContext("/app/installations/" + INSTALLATION_ID + "/access_tokens", exchange -> {
            accessTokenHits.incrementAndGet();
            writeJson(exchange, 422, "{\"message\":\"There are no repositories selected that match the request.\"}");
        });

        Map<String, Object> redisStore = new ConcurrentHashMap<>();
        configureEncryptedRedisCache(redisStore);

        Vcs vcs = createVcs();
        VcsTokenAcquisitionException e = assertThrows(VcsTokenAcquisitionException.class,
                () -> subject.getReadOnlyRepositoryAccessToken(vcs, new String[] { OWNER, REPO }));

        assertFalse(e.isRetryable());
        assertTrue(redisStore.isEmpty());
    }

    private EncryptionService configureEncryptedRedisCache(Map<String, Object> backingMap) {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(any())).thenAnswer(inv -> backingMap.get(inv.getArgument(0)));
        org.mockito.Mockito.lenient().doAnswer(inv -> {
            backingMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(any(), any(), any(Duration.class));

        EncryptionService encryptionService = new EncryptionService();
        ReflectionTestUtils.setField(encryptionService, "internalToken", "test-internal-secret-for-github-cache");
        subject.redisTemplate = redisTemplate;
        subject.encryptionService = encryptionService;
        return encryptionService;
    }
}
