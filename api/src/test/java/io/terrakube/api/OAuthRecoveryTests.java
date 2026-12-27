package io.terrakube.api;

import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.junit.jupiter.api.extension.ExtendWith;
import java.util.concurrent.CountDownLatch;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import org.junit.jupiter.params.provider.ValueSource;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.plugin.vcs.OAuthRecovery;
import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.vcs.discovery.gitlab.GitLabRepositoryDiscoveryService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.time.Duration;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class OAuthRecoveryTests extends ServerApplicationTests {
    @Autowired OAuthRecovery recovery;
    @Autowired TokenService tokens;
    @Autowired VcsOAuthStateService states;
    @MockitoSpyBean GitLabTokenService gitLab;
    @Autowired GitLabRepositoryDiscoveryService discovery;
    private Vcs connection;

    private Vcs store(VcsType type, VcsStatus status) {
        Vcs v = new Vcs();
        v.setName("recovery-" + UUID.randomUUID());
        v.setDescription("OAuth recovery test");
        v.setOrganization(organizationRepository.findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow());
        v.setClientId("client");
        v.setClientSecret("secret");
        v.setEndpoint(wireMockServer.baseUrl());
        v.setApiUrl(wireMockServer.baseUrl());
        v.setVcsType(type);
        v.setAccessToken("old");
        v.setRefreshToken("original");
        v.setTokenExpiration(new Date(0));
        v.setStatus(status);
        connection = vcsRepository.save(v);
        return connection;
    }

    @AfterEach
    void cleanup() throws Exception {
        wireMockServer.resetAll();
        if (connection != null) {
            scheduler.deleteJob(org.quartz.JobKey.jobKey("TerrakubeV2_Vcs_" + connection.getId()));
            vcsRepository.deleteById(connection.getId());
        }
    }

    private Vcs latest() {
        return vcsRepository.findById(connection.getId()).orElseThrow();
    }

    private void stubSuccess(int delay) {
        wireMockServer.stubFor(post(anyUrl()).willReturn(okJson("""
                {"access_token":"new","refresh_token":"rotated","expires_in":3600}
                """).withFixedDelay(delay)));
    }

    @Test
    void legacyCronStillRenewsBeforeTheNextHourlyFireBeforeMigration() {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        v.setTokenExpiration(new Date(System.currentTimeMillis() + 1_800_000));
        vcsRepository.save(v);
        stubSuccess(0);
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getAccessToken()).isEqualTo("old");
        recovery.refresh(v.getId(), "legacy");
        assertThat(latest().getAccessToken()).isEqualTo("new");
    }

    @ParameterizedTest
    @EnumSource(value = VcsType.class, names = {"GITLAB", "BITBUCKET", "AZURE_DEVOPS"})
    void recoversExistingErrorAndSkipsHealthyConnection(VcsType type) {
        Vcs v = store(type, VcsStatus.ERROR);
        stubSuccess(0);
        assertThat(vcsRepository.dueForRefresh(new Date(), new Date(), PageRequest.of(0, 100))).contains(v.getId());
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getStatus()).isEqualTo(VcsStatus.COMPLETED);
        assertThat(latest().getRefreshToken()).isEqualTo("rotated");
        assertThat(latest().getTokenExpiration()).isAfter(new Date());
        recovery.refresh(v.getId(), "sweep");
        assertThat(recovery.accessToken(latest())).isEqualTo("new");
        wireMockServer.verify(1, postRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @EnumSource(value = VcsType.class, names = {"GITLAB", "BITBUCKET", "AZURE_DEVOPS"})
    void expiredTokenReadsNeverInitiateRenewal(VcsType type) {
        Vcs v = store(type, VcsStatus.COMPLETED);
        stubSuccess(0);
        assertThatThrownBy(() -> recovery.accessToken(v))
                .isInstanceOf(OAuthUnavailableException.class).hasMessageContaining("temporarily");
        wireMockServer.verify(0, postRequestedFor(anyUrl()));
        assertThat(latest().getRefreshClaim()).isNull();
        assertThat(latest().getRefreshAfter()).isNull();
        assertThat(latest().getRefreshToken()).isEqualTo("original");
    }

    @Test
    void discoveryUsesOnlyStoredCredentialsBeforeAndAfterScheduledRenewal() throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        stubSuccess(800);
        var sweep = CompletableFuture.runAsync(() -> recovery.refresh(v.getId(), "sweep"));
        await().atMost(Duration.ofSeconds(5)).until(() -> latest().getRefreshClaim() != null);
        recovery.refresh(v.getId(), "sweep");
        wireMockServer.stubFor(get(urlPathEqualTo("/groups")).willReturn(okJson("[]")));
        assertThatThrownBy(() -> discovery.listGroups(v)).isInstanceOf(OAuthUnavailableException.class);
        wireMockServer.verify(0, getRequestedFor(anyUrl()));
        sweep.get(5, TimeUnit.SECONDS);
        discovery.listGroups(latest());
        wireMockServer.verify(getRequestedFor(urlPathEqualTo("/groups")).withHeader("Authorization", equalTo("Bearer new")));
        wireMockServer.verify(1, postRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9999999999999999999999999", "86400", "Fri, 31 Dec 9999 23:59:59 GMT"})
    void capsProviderDelay(String header) {
        Vcs v = store(VcsType.BITBUCKET, VcsStatus.COMPLETED);
        wireMockServer.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(429).withHeader("Retry-After", header)));
        long start = System.currentTimeMillis();
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getRefreshAfter().getTime()).isBetween(start + 900_000, System.currentTimeMillis() + 900_000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"clientSecret", "callback", "apiUrl", "invalidGrant"})
    void renewalDiscardsResultsAfterSettingsChange(String setting) throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        if ("invalidGrant".equals(setting)) {
            wireMockServer.stubFor(post(anyUrl()).willReturn(badRequest().withBody("{\"error\":\"invalid_grant\"}")));
        } else {
            stubSuccess(0);
        }
        org.mockito.Mockito.doAnswer(invocation -> {
            Vcs edited = latest();
            switch (setting) {
                case "clientSecret" -> edited.setClientSecret("changed");
                case "callback" -> edited.setCallback("changed");
                case "apiUrl", "invalidGrant" -> edited.setApiUrl("https://changed.example.org");
                default -> throw new AssertionError(setting);
            }
            vcsRepository.saveAndFlush(edited);
            return invocation.callRealMethod();
        }).when(gitLab).refreshAccessToken(v.getId().toString(), "client", "secret", "original", null, v.getEndpoint());
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getStatus()).isEqualTo(VcsStatus.COMPLETED);
        assertThat(latest().getAccessToken()).isEqualTo("old");
        assertThat(latest().getRefreshToken()).isEqualTo("original");
    }

    private Vcs beginConnect(Vcs v) {
        String state = states.issue(v.getId());
        Vcs attempt = states.consume(v.getId().toString(), state);
        assertThat(attempt).isNotNull();
        assertThat(states.consume(v.getId().toString(), state)).isNull();
        return attempt;
    }

    private void duringFirstExchange(Vcs v, Runnable action) throws Exception {
        stubSuccess(0);
        wireMockServer.stubFor(post(urlPathEqualTo("/oauth/token")).withQueryParam("code", equalTo("first"))
                .willReturn(okJson("""
                        {"access_token":"stale","refresh_token":"stale-refresh","expires_in":3600}
                        """)));
        org.mockito.Mockito.doAnswer(invocation -> {
            action.run();
            return invocation.callRealMethod();
        }).when(gitLab).getAccessToken(v.getId().toString(), "client", "secret", "first", null, v.getEndpoint());
    }

    @Test
    void connectDiscardsResponseAfterApiUrlChange() throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.PENDING);
        duringFirstExchange(v, () -> {
            Vcs edited = latest();
            edited.setApiUrl("https://changed.example.org");
            vcsRepository.saveAndFlush(edited);
        });
        assertThat(tokens.generateAccessToken(beginConnect(v), "first").connected()).isFalse();
        assertThat(latest().getAccessToken()).isEqualTo("old");
    }

    @Test
    void lateConnectCannotOverwriteNewerCredentials() throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.PENDING);
        duringFirstExchange(v, () ->
                assertThat(tokens.generateAccessToken(beginConnect(v), "second").connected()).isTrue());
        assertThat(tokens.generateAccessToken(beginConnect(v), "first").connected()).isFalse();
        Vcs saved = latest();
        assertThat(saved.getAccessToken()).isEqualTo("new");
        assertThat(saved.getRefreshToken()).isEqualTo("rotated");
        assertThat(saved.getStatus()).isEqualTo(VcsStatus.COMPLETED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newerPendingConnectSupersedesBothSuccessAndFailure(boolean fail) throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.PENDING);
        duringFirstExchange(v, () -> {
            states.issue(v.getId());
            if (fail) throw new IllegalStateException("provider failed");
        });
        assertThat(tokens.generateAccessToken(beginConnect(v), "first").connected()).isFalse();
        Vcs saved = latest();
        assertThat(saved.getStatus()).isEqualTo(VcsStatus.PENDING);
        assertThat(saved.getAccessToken()).isEqualTo("old");
        assertThat(saved.getOauthStateHash()).isNotNull();
        assertThat(saved.getOauthStateExpiration()).isNotNull();
    }

    @Test
    void callbackSupersedesBackoffWrittenDuringExchange() throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        stubSuccess(0);
        var exchanging = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            exchanging.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Callback was blocked");
            return invocation.callRealMethod();
        }).when(gitLab).getAccessToken(v.getId().toString(), "client", "secret", "code", null, v.getEndpoint());
        Vcs attempt = beginConnect(v);
        var callback = CompletableFuture.supplyAsync(() -> tokens.generateAccessToken(attempt, "code"));
        assertThat(exchanging.await(5, TimeUnit.SECONDS)).isTrue();
        Vcs claimed = latest();
        claimed.setRefreshClaim(UUID.randomUUID().toString());
        claimed.setRefreshFailures(2);
        claimed.setRefreshAfter(new Date(System.currentTimeMillis() + 60_000));
        vcsRepository.saveAndFlush(claimed);
        release.countDown();
        assertThat(callback.get(5, TimeUnit.SECONDS).connected()).isTrue();
        var saved = latest();
        assertThat(saved.getRefreshToken()).isEqualTo("rotated");
        assertThat(saved.getRefreshAfter()).isNull();
        assertThat(saved.getRefreshFailures()).isNull();
        assertThat(saved.getRefreshClaim()).isNull();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void backsOffRateLimitsWithoutLosingRefreshToken(CapturedOutput output) {
        Vcs v = store(VcsType.BITBUCKET, VcsStatus.COMPLETED);
        wireMockServer.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(429).withHeader("Retry-After", "120")
                .withBody("sensitive-provider-body")));
        recovery.refresh(v.getId(), "sweep");
        assertThat(output.getAll()).contains("reason=HTTP_429").doesNotContain("sensitive-provider-body");
        assertThat(latest().getRefreshAfter()).isAfter(new Date(System.currentTimeMillis() + 110_000));
        assertThat(latest().getRefreshFailures()).isEqualTo(1);
        assertThat(latest().getRefreshToken()).isEqualTo("original");
        assertThat(latest().getStatus()).isEqualTo(VcsStatus.COMPLETED);
        assertThatThrownBy(() -> recovery.accessToken(v)).hasMessageContaining("temporarily");
        wireMockServer.verify(1, postRequestedFor(anyUrl()));
        Vcs retry = latest();
        retry.setRefreshAfter(new Date(0));
        vcsRepository.save(retry);
        stubSuccess(0);
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getRefreshAfter()).isNull();
        assertThat(latest().getRefreshFailures()).isNull();
        assertThat(latest().getAccessToken()).isEqualTo("new");
    }

    @Test
    void missingRefreshTokenRequiresReconnectWithoutContactingProvider() {
        Vcs v = store(VcsType.GITLAB, VcsStatus.ERROR);
        v.setRefreshToken(null);
        vcsRepository.save(v);
        assertThatThrownBy(() -> recovery.accessToken(v)).hasMessageContaining("Reconnect");
        assertThat(vcsRepository.dueForRefresh(new Date(), new Date(), PageRequest.of(0, 100)))
                .doesNotContain(v.getId());
        wireMockServer.verify(0, postRequestedFor(anyUrl()));
    }

    @Test
    void temporaryOutageKeepsStillValidCredential() {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        v.setTokenExpiration(new Date(System.currentTimeMillis() + 120_000));
        vcsRepository.save(v);
        wireMockServer.stubFor(post(anyUrl()).willReturn(serverError()));
        recovery.refresh(v.getId(), "sweep");
        assertThat(recovery.accessToken(latest())).isEqualTo("old");
        assertThat(latest().getRefreshAfter()).isNotNull();
        wireMockServer.verify(1, postRequestedFor(anyUrl()));
    }

    @Test
    void invalidGrantRequiresReconnectAndStopsRetries() {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        wireMockServer.stubFor(post(anyUrl()).willReturn(badRequest().withBody("{\"error\":\"invalid_grant\"}")));
        recovery.refresh(v.getId(), "sweep");
        assertThatThrownBy(() -> recovery.accessToken(latest())).hasMessageContaining("Reconnect");
        recovery.refresh(v.getId(), "sweep");
        assertThat(latest().getStatus()).isEqualTo(VcsStatus.ERROR);
        assertThat(latest().getRefreshToken()).isNull();
        wireMockServer.verify(1, postRequestedFor(anyUrl()));
    }

    @Test
    void lateResponseCannotOverwriteAReconnect() throws Exception {
        Vcs v = store(VcsType.GITLAB, VcsStatus.COMPLETED);
        stubSuccess(1000);
        var sweep = CompletableFuture.runAsync(() -> recovery.refresh(v.getId(), "sweep"));
        await().atMost(Duration.ofSeconds(5)).until(() -> latest().getRefreshClaim() != null);
        Vcs reconnected = latest();
        reconnected.setRefreshClaim(null);
        reconnected.setRefreshAfter(null);
        reconnected.setAccessToken("reconnected");
        reconnected.setRefreshToken("replacement");
        reconnected.setTokenExpiration(new Date(System.currentTimeMillis() + 3600_000));
        vcsRepository.save(reconnected);
        sweep.get(5, TimeUnit.SECONDS);
        assertThat(latest().getAccessToken()).isEqualTo("reconnected");
        assertThat(latest().getRefreshToken()).isEqualTo("replacement");
    }

    @Test
    void abandonedClaimExpiresButPendingCredentialsNeverRefresh() {
        Vcs v = store(VcsType.AZURE_DEVOPS, VcsStatus.PENDING);
        recovery.refresh(v.getId(), "sweep");
        wireMockServer.verify(0, postRequestedFor(anyUrl()));
        v.setStatus(VcsStatus.COMPLETED);
        v.setRefreshClaim("lost");
        v.setRefreshAfter(new Date(0));
        vcsRepository.save(v);
        stubSuccess(0);
        recovery.refresh(v.getId(), "sweep");
        assertThat(recovery.accessToken(latest())).isEqualTo("new");
        assertThat(latest().getRefreshClaim()).isNull();
    }
}
