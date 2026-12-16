package io.terrakube.api.plugin.token.dynamic;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSSigner;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Vault login runs while the scheduler holds a job's execution lock, so it has to finish or
 * fail in bounded time, fail the job instead of continuing without a token, and keep the JWT,
 * the Vault response and the client token out of logs and messages.
 */
class DynamicCredentialsVaultTest {

    private static final String LOGIN = "/v1/auth/jwt/login";
    private static final String CLIENT_TOKEN = "hvs.secret-client-token";

    @TempDir
    static Path tempDir;

    private static Path privateKeyFile;

    private WireMockServer vault;
    private DynamicCredentialsService service;
    private ListAppender<ILoggingEvent> logs;
    private Logger serviceLogger;

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        privateKeyFile = tempDir.resolve("private.pem");
        Files.writeString(privateKeyFile, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----");
    }

    @BeforeEach
    void setUp() {
        vault = new WireMockServer(options().dynamicPort());
        vault.start();

        service = new DynamicCredentialsService();
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(service, "webClientBuilder", WebClient.builder());
        ReflectionTestUtils.setField(service, "hostname", "terrakube.example.com");
        ReflectionTestUtils.setField(service, "overrideHostname", "");
        service.signingProvider = new PemDynamicCredentialSigner("", privateKeyFile.toString());
        ReflectionTestUtils.setField(service, "kid", "kid");
        ReflectionTestUtils.setField(service, "dynamicCredentialTtl", 30);
        ReflectionTestUtils.setField(service, "vaultConnectTimeoutSeconds", 3);
        ReflectionTestUtils.setField(service, "vaultReadTimeoutSeconds", 10);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 20);
        ReflectionTestUtils.setField(service, "vaultTotalDeadlineSeconds", 40);

        logs = new ListAppender<>();
        logs.start();
        serviceLogger = (Logger) LoggerFactory.getLogger(DynamicCredentialsService.class);
        serviceLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        serviceLogger.detachAppender(logs);
        vault.stop();
    }

    @Test
    void successfulLoginPutsTheClientTokenInTheEnvironment() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));

        HashMap<String, String> result = service.generateDynamicCredentialsVault(job(), env(), null);

        assertThat(result).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void authenticationDenialFailsTheJobAndIsNotRetried() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(aResponse().withStatus(403)
                .withBody("{\"errors\": [\"permission denied\"]}")));
        HashMap<String, String> env = env();

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining("permission denied");

        assertThat(env).doesNotContainKey("VAULT_TOKEN");
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aServerErrorIsRetriedOnceThenFails() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(aResponse().withStatus(503).withBody("sealed")));

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageNotContaining("sealed");

        vault.verify(2, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aTransientServerErrorThenSuccessReturnsTheToken() {
        vault.stubFor(post(urlEqualTo(LOGIN)).inScenario("flaky").whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503)).willSetStateTo("up"));
        vault.stubFor(post(urlEqualTo(LOGIN)).inScenario("flaky").whenScenarioStateIs("up")
                .willReturn(okJson(loginResponse(CLIENT_TOKEN))));

        assertThat(service.generateDynamicCredentialsVault(job(), env(), null)).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
        vault.verify(2, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aDelayedResponseFailsAtTheReadTimeoutNotAfterTheLongDelay() {
        ReflectionTestUtils.setField(service, "vaultReadTimeoutSeconds", 1);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 5);
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN)).withFixedDelay(30_000)));

        long start = System.nanoTime();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class);

        assertThat(secondsSince(start)).isLessThan(8);
    }

    @Test
    void theOverallDeadlineBoundsTheLoginIncludingRetries() {
        ReflectionTestUtils.setField(service, "vaultReadTimeoutSeconds", 10);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 2);
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN)).withFixedDelay(30_000)));

        long start = System.nanoTime();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("within 2 seconds");

        assertThat(secondsSince(start)).isLessThan(5);
    }

    @Test
    void aRedirectIsNotFollowedAndFailsTheJobWithItsStatus() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(aResponse().withStatus(307)
                .withHeader("Location", "http://127.0.0.1:1/elsewhere")));
        HashMap<String, String> env = env();

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("HTTP 307");

        assertThat(env).doesNotContainKey("VAULT_TOKEN");
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aConnectionThatCannotBeEstablishedFailsAtTheConnectTimeout() {
        ReflectionTestUtils.setField(service, "vaultConnectTimeoutSeconds", 1);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 5);
        HashMap<String, String> env = env();
        // 10.255.255.1 is not routable from a test machine, so the TCP handshake stalls instead of failing fast.
        env.put("VAULT_ADDR", "http://10.255.255.1:8200");

        long start = System.nanoTime();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env, null))
                .isInstanceOf(DynamicCredentialsException.class);

        assertThat(secondsSince(start)).isLessThan(8);
    }

    @Test
    void aConnectionResetFailsTheJob() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class);
    }

    @Test
    void malformedAndEmptyResponsesFailTheJobWithoutAToken() {
        for (String body : new String[] {"", "not json", "{}", "{\"auth\": null}", "{\"auth\": {}}",
                "{\"auth\": {\"client_token\": \"\"}}", "{\"auth\": {\"client_token\": \"  \"}}",
                "{\"auth\": {\"client_token\": null}}", "{\"auth\": {\"client_token\": 42}}"}) {
            vault.resetAll();
            vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(body)));
            HashMap<String, String> env = env();

            assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env, null))
                    .as("response body: '%s'", body)
                    .isInstanceOf(DynamicCredentialsException.class);
            assertThat(env).as("response body: '%s'", body).doesNotContainKey("VAULT_TOKEN");
        }
    }

    @Test
    void missingConfigurationFailsBeforeAnyRequest() {
        HashMap<String, String> noAddress = env();
        noAddress.remove("VAULT_ADDR");
        HashMap<String, String> noRole = env();
        noRole.remove("WORKLOAD_IDENTITY_VAULT_ROLE");

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), noAddress, null))
                .isInstanceOf(DynamicCredentialsException.class).hasMessageContaining("VAULT_ADDR");
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), noRole, null))
                .isInstanceOf(DynamicCredentialsException.class).hasMessageContaining("WORKLOAD_IDENTITY_VAULT_ROLE");

        vault.verify(0, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aMissingSigningKeyFailsInsteadOfSendingAnEmptyJwt() {
        service.signingProvider = new PemDynamicCredentialSigner("", "");

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class);

        vault.verify(0, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void roleAndJwtAreSentAsJsonNotInterpolatedIntoIt() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE", "role\",\"admin\":\"true");

        service.generateDynamicCredentialsVault(job(), env, null);

        vault.verify(postRequestedFor(urlEqualTo(LOGIN))
                .withRequestBody(matchingJsonPath("$.role", equalTo("role\",\"admin\":\"true")))
                .withRequestBody(notMatching(".*\"admin\":\"true\"\\s*[,}].*")));
    }

    @Test
    void credentialsAreNeverLogged() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("WORKLOAD_IDENTITY_AUDIENCE_AZURE", "api://AzureADTokenExchange");
        env.put("WORKLOAD_IDENTITY_AUDIENCE_AWS", "sts.amazonaws.com");
        env.put("WORKLOAD_IDENTITY_ROLE_AWS", "arn:aws:iam::123456789012:role/test-role");
        env.put("WORKLOAD_IDENTITY_AUDIENCE_GCP", "//iam.googleapis.com/pool/provider");
        env.put("WORKLOAD_IDENTITY_SERVICE_ACCOUNT_EMAIL", "sa@project.iam.gserviceaccount.com");

        service.generateDynamicCredentialsVault(job(), env, null);
        service.generateDynamicCredentialsAzure(job(), env, null);
        service.generateDynamicCredentialsAws(job(), env, null);
        service.generateDynamicCredentialsGcp(job(), env, null);

        String everything = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (a, b) -> a + "\n" + b);
        for (String secret : new String[] {CLIENT_TOKEN, env.get("ARM_OIDC_TOKEN"),
                env.get("TERRAKUBE_AWS_CREDENTIALS_FILE"), env.get("TERRAKUBE_GCP_CREDENTIALS_FILE")}) {
            assertThat(secret).isNotBlank();
            assertThat(everything).doesNotContain(secret);
        }
        assertThat(everything).doesNotContain("client_token");
    }

    @Test
    void failureLogsAndMessagesDoNotContainTheResponseBody() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(aResponse().withStatus(500)
                .withBody("{\"auth\":{\"client_token\":\"" + CLIENT_TOKEN + "\"}} stack trace")));

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job(), env(), null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageNotContaining(CLIENT_TOKEN);

        assertThat(logs.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(CLIENT_TOKEN).doesNotContain("stack trace");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    void usesPlanRoleOnPlanAndBaseRoleWhenPlanRoleIsBlank() {
        vault.stubFor(post(urlEqualTo(LOGIN))
                .withRequestBody(matchingJsonPath("$.role", equalTo("terrakube-plan-role")))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(loginResponse("plan-vault-token"))));
        vault.stubFor(post(urlEqualTo(LOGIN))
                .withRequestBody(matchingJsonPath("$.role", equalTo("terrakube-role")))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(loginResponse(CLIENT_TOKEN))));

        HashMap<String, String> withPlanRole = env();
        withPlanRole.put("WORKLOAD_IDENTITY_VAULT_ROLE_PLAN", "terrakube-plan-role");
        service.generateDynamicCredentialsVault(job(), withPlanRole, "plan");
        assertThat(withPlanRole).containsEntry("VAULT_TOKEN", "plan-vault-token");

        HashMap<String, String> withBlankPlanRole = env();
        withBlankPlanRole.put("WORKLOAD_IDENTITY_VAULT_ROLE_PLAN", "   ");
        service.generateDynamicCredentialsVault(job(), withBlankPlanRole, "plan");
        assertThat(withBlankPlanRole).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
    }

    @Test
    void applyFailsBeforeHttpWhenBaseRoleUnsetEvenIfPlanRoleConfigured() {
        Job testJob = job();
        HashMap<String, String> env = env();
        env.remove("WORKLOAD_IDENTITY_VAULT_ROLE");
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE_PLAN", "terrakube-plan-role");

        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(testJob, env, "apply"))
                .isInstanceOf(DynamicCredentialsException.class);
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void planWithOptInNeverLogsCredentials() {
        vault.stubFor(post(urlEqualTo(LOGIN))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(loginResponse(CLIENT_TOKEN))));

        HashMap<String, String> env = env();
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE_PLAN", "terrakube-plan-role");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE", "true");

        service.generateDynamicCredentialsVault(job(), env, "plan");

        assertThat(env).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
        assertThat(logs.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(CLIENT_TOKEN);
            assertThat(event.getFormattedMessage()).doesNotContain("eyJ");
        });
    }

    @Test
    void theDefaultAndEachTagLogInWithTheirOwnAddressNamespacePathRoleAndAudience() throws Exception {
        WireMockServer otherVault = new WireMockServer(options().dynamicPort());
        otherVault.start();
        try {
            vault.stubFor(post(urlEqualTo(LOGIN)).withHeader("X-Vault-Namespace", absent())
                    .withRequestBody(matchingJsonPath("$.role", equalTo("terrakube-role")))
                    .willReturn(okJson(loginResponse("default-token"))));
            vault.stubFor(post(urlEqualTo("/v1/auth/jwt-ops/login")).withHeader("X-Vault-Namespace", equalTo("ops"))
                    .withRequestBody(matchingJsonPath("$.role", equalTo("ops-role")))
                    .willReturn(okJson(loginResponse("ops-token"))));
            otherVault.stubFor(post(urlEqualTo("/v1/auth/jwt-shared/login"))
                    .withHeader("X-Vault-Namespace", equalTo("team-a"))
                    .withRequestBody(matchingJsonPath("$.role", equalTo("shared-role")))
                    .willReturn(okJson(loginResponse("shared-token"))));
            HashMap<String, String> env = env();
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OPS", "true");
            putTag(env, "SHARED", otherVault.baseUrl(), "shared-role");
            env.put("VAULT_NAMESPACE_SHARED", "team-a");
            env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH_SHARED", "jwt-shared");
            env.put("WORKLOAD_IDENTITY_VAULT_AUDIENCE_SHARED", "shared.example.com");
            putTag(env, "OPS", vault.baseUrl(), "ops-role");
            env.put("VAULT_NAMESPACE_OPS", "ops");
            env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH_OPS", "jwt-ops");
            env.put("WORKLOAD_IDENTITY_VAULT_AUDIENCE_OPS", "ops.example.com");

            HashMap<String, String> result = service.generateDynamicCredentialsVault(job(), env, null);

            assertThat(result)
                    .containsEntry("VAULT_TOKEN", "default-token")
                    .containsEntry("VAULT_TOKEN_SHARED", "shared-token")
                    .containsEntry("TF_VAR_terrakube_vault_token_shared", "shared-token")
                    .containsEntry("VAULT_TOKEN_OPS", "ops-token")
                    .containsEntry("TF_VAR_terrakube_vault_token_ops", "ops-token");
            assertThat(audienceOfTheOnlyLogin(vault, LOGIN)).isEqualTo("vault.example.com");
            assertThat(audienceOfTheOnlyLogin(vault, "/v1/auth/jwt-ops/login")).isEqualTo("ops.example.com");
            assertThat(audienceOfTheOnlyLogin(otherVault, "/v1/auth/jwt-shared/login")).isEqualTo("shared.example.com");
            assertThat(vault.getAllServeEvents()).hasSize(2);
            assertThat(otherVault.getAllServeEvents()).hasSize(1);
        } finally {
            otherVault.stop();
        }
    }

    @Test
    void aTagUsesItsOwnPlanRoleOnPlanAndNeverTheDefaultOnes() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = new HashMap<>();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE_SHARED_PLAN", "shared-plan-role");
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE_PLAN", "default-plan-role");

        service.generateDynamicCredentialsVault(job(), new HashMap<>(env), "plan");
        service.generateDynamicCredentialsVault(job(), new HashMap<>(env), "apply");

        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)).withRequestBody(matchingJsonPath("$.role", equalTo("shared-plan-role"))));
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)).withRequestBody(matchingJsonPath("$.role", equalTo("shared-role"))));
        vault.verify(2, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void aTaggedConfigurationWorksWithoutTheDefaultOne() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = new HashMap<>();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");

        HashMap<String, String> result = service.generateDynamicCredentialsVault(job(), env, null);

        assertThat(result)
                .containsEntry("VAULT_TOKEN_SHARED", CLIENT_TOKEN)
                .containsEntry("TF_VAR_terrakube_vault_token_shared", CLIENT_TOKEN)
                .doesNotContainKey("VAULT_TOKEN");
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)).withRequestBody(matchingJsonPath("$.role", equalTo("shared-role"))));
    }

    @Test
    void aTagWithoutItsOwnAddressOrRoleFailsNamingTheTagAndDoesNotBorrowTheDefaultOnes() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        // The default configuration is enabled and complete, and it sorts first: the empty request log below proves
        // that the incomplete tag is found before any login.
        HashMap<String, String> noAddress = env();
        noAddress.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
        noAddress.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        noAddress.put("WORKLOAD_IDENTITY_VAULT_ROLE_SHARED", "shared-role");
        HashMap<String, String> noRole = env();
        noRole.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
        noRole.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        noRole.put("VAULT_ADDR_SHARED", vault.baseUrl());

        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, noAddress, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessage("Vault dynamic credentials [SHARED]: VAULT_ADDR_SHARED is not set");
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, noRole, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessage("Vault dynamic credentials [SHARED]: WORKLOAD_IDENTITY_VAULT_ROLE_SHARED is not set");

        assertThat(noAddress).doesNotContainKeys("VAULT_TOKEN", "VAULT_TOKEN_SHARED");
        assertThat(noRole).doesNotContainKeys("VAULT_TOKEN", "VAULT_TOKEN_SHARED");
        // Every configuration is checked before the first login, so the default one did not log in either.
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void aTagNeedsItsOwnAudienceWhileTheDefaultConfigurationDoesNot() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> tagged = new HashMap<>();
        tagged.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(tagged, "SHARED", vault.baseUrl(), "shared-role");
        tagged.remove("WORKLOAD_IDENTITY_VAULT_AUDIENCE_SHARED");
        tagged.put("WORKLOAD_IDENTITY_VAULT_AUDIENCE", "vault.example.com");

        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, tagged, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessage("Vault dynamic credentials [SHARED]: WORKLOAD_IDENTITY_VAULT_AUDIENCE_SHARED is not set");
        assertThat(vault.getAllServeEvents()).isEmpty();

        HashMap<String, String> defaultWithoutAudience = env();
        defaultWithoutAudience.remove("WORKLOAD_IDENTITY_VAULT_AUDIENCE");
        assertThat(service.generateDynamicCredentialsVault(job(), defaultWithoutAudience, null))
                .containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
    }

    @Test
    void aBareTagDoesNotBorrowTheDefaultNamespaceAuthPathOrAudience() throws Exception {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("VAULT_NAMESPACE", "default-namespace");
        env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH", "default-jwt");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");

        assertThat(service.generateDynamicCredentialsVault(job(), env, null))
                .containsEntry("VAULT_TOKEN_SHARED", CLIENT_TOKEN)
                .doesNotContainKey("VAULT_TOKEN");

        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)).withoutHeader("X-Vault-Namespace"));
        assertThat(vault.getAllServeEvents()).hasSize(1);
        assertThat(audienceOfTheOnlyLogin(vault, LOGIN)).isEqualTo("shared.example.com");
    }

    @Test
    void aFlagSetToFalseDisablesItsConfiguration() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", " FALSE ");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "1");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");
        // Disabled, so neither its missing settings nor the limit on tags matter.
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OFF", "false");

        HashMap<String, String> result = service.generateDynamicCredentialsVault(job(), env, null);

        assertThat(result).containsEntry("VAULT_TOKEN_SHARED", CLIENT_TOKEN)
                .doesNotContainKey("VAULT_TOKEN")
                .doesNotContainKey("VAULT_TOKEN_OFF");
        vault.verify(1, postRequestedFor(urlEqualTo(LOGIN)));
    }

    @Test
    void vaultIsEnabledOnlyByAFlagThatIsNotFalse() {
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of())).isFalse();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "false"))).isFalse();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OPS", "False"))).isFalse();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT", ""))).isTrue();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OPS", "true"))).isTrue();
    }

    @Test
    void aTagWhoseJwtCannotBeGeneratedFailsNamingTheTag() {
        service.signingProvider = new PemDynamicCredentialSigner("", "");
        HashMap<String, String> env = new HashMap<>();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");

        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageStartingWith("Vault dynamic credentials [SHARED]: ");
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void oneTotalDeadlineBoundsAllTheLogins() {
        // Each login answers within its own deadline, but the second one starts with less than that left in total.
        ReflectionTestUtils.setField(service, "vaultReadTimeoutSeconds", 10);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 2);
        ReflectionTestUtils.setField(service, "vaultTotalDeadlineSeconds", 3);
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN)).withFixedDelay(1_500)));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
        for (String tag : new String[] {"A", "B", "C"}) {
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_" + tag, "true");
            putTag(env, tag, vault.baseUrl(), "role-" + tag);
        }

        Job job = job();
        long start = System.nanoTime();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                // Names the configuration that was logging in when the total deadline expired: the default one ends
                // at 1.5 s, so A starts with less than its own deadline left and runs out of the total one.
                .hasMessage("Vault dynamic credentials [A]: the Vault logins did not finish within 3 seconds");

        assertThat(secondsSince(start)).isLessThan(5);
        assertThat(env).doesNotContainKeys("VAULT_TOKEN", "VAULT_TOKEN_A", "VAULT_TOKEN_B", "VAULT_TOKEN_C");
    }

    @Test
    void theTotalDeadlineIsNeverShorterThanOneLogin() {
        ReflectionTestUtils.setField(service, "vaultReadTimeoutSeconds", 10);
        ReflectionTestUtils.setField(service, "vaultDeadlineSeconds", 4);
        ReflectionTestUtils.setField(service, "vaultTotalDeadlineSeconds", 1);
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN)).withFixedDelay(2_000)));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");

        service.generateDynamicCredentialsVault(job(), env, null);

        assertThat(env).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
    }

    @Test
    void anInvalidTagIsShownTruncatedAndWithoutUnexpectedCharacters() {
        String tag = "X".repeat(50) + "\n$(id)";
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_" + tag, "true");
        HashMap<String, String> controlCharacters = env();
        controlCharacters.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_a\nb$c", "true");

        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("the tag '" + "X".repeat(40) + "...'")
                .hasMessageNotContaining("X".repeat(41))
                .hasMessageNotContaining("$(id)");
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, controlCharacters, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("the tag 'a?b?c'")
                .hasMessageNotContaining("\n");
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void invalidTagsAreRefusedBeforeAnyRequest() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        for (String tag : new String[] {"shared", "Shared", "PLAN", "SHARED_PLAN", "_SHARED", "", "A-B", "A".repeat(33)}) {
            HashMap<String, String> env = env();
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_" + tag, "true");
            putTag(env, tag, vault.baseUrl(), "shared-role");

            Job job = job();
            assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                    .as("tag '%s'", tag)
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageContaining("the tag '" + tag.replace('-', '?') + "'");
            assertThat(env).as("tag '%s'", tag).doesNotContainKey("VAULT_TOKEN");
        }
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void tenTagsLogInAndElevenAreRefusedBeforeAnyRequest() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = new HashMap<>();
        for (int i = 1; i <= 10; i++) {
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_T" + i, "true");
            putTag(env, "T" + i, vault.baseUrl(), "role-" + i);
        }

        HashMap<String, String> result = service.generateDynamicCredentialsVault(job(), new HashMap<>(env), null);
        assertThat(result).containsEntry("VAULT_TOKEN_T10", CLIENT_TOKEN).containsEntry("TF_VAR_terrakube_vault_token_t1", CLIENT_TOKEN);
        vault.verify(10, postRequestedFor(urlEqualTo(LOGIN)));

        vault.resetRequests();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_T11", "true");
        putTag(env, "T11", vault.baseUrl(), "role-11");
        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("11 tagged configurations")
                .hasMessageContaining("at most 10");
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void aFailedTaggedLoginFailsTheWholeCallNamingTheTagWithoutAnyToken() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        vault.stubFor(post(urlEqualTo("/v1/auth/jwt-ops/login")).willReturn(aResponse().withStatus(403)
                .withBody("{\"errors\": [\"permission denied\"], \"client_token\": \"" + CLIENT_TOKEN + "\"}")));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");
        putTag(env, "OPS", vault.baseUrl(), "ops-role");
        env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH_OPS", "jwt-ops");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OPS", "true");

        Job job = job();
        assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                .isInstanceOf(DynamicCredentialsException.class)
                .hasMessageStartingWith("Vault dynamic credentials [OPS]: ")
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining(CLIENT_TOKEN)
                .hasMessageNotContaining("permission denied")
                .hasMessageNotContaining("eyJ");

        assertThat(env).doesNotContainKeys("VAULT_TOKEN", "VAULT_TOKEN_SHARED", "TF_VAR_terrakube_vault_token_shared",
                "VAULT_TOKEN_OPS", "TF_VAR_terrakube_vault_token_ops");
        assertThat(logs.list).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .doesNotContain(CLIENT_TOKEN).doesNotContain("eyJ"));
    }

    @Test
    void aTaggedFlagAloneEnablesVault() {
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true"))).isTrue();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true"))).isTrue();
        assertThat(DynamicCredentialsService.isVaultEnabled(Map.of("VAULT_ADDR_SHARED", "http://vault",
                "ENABLE_DYNAMIC_CREDENTIALS_AWS", "true"))).isFalse();
    }

    @Test
    void anIncompleteConfigurationFailsBeforeAnyJwtIsSigned() {
        AtomicInteger signerCalls = countSignerCalls();
        // The default configuration is complete and sorts first, the tagged one misses each required setting in turn.
        for (String missing : new String[] {"VAULT_ADDR_SHARED", "WORKLOAD_IDENTITY_VAULT_ROLE_SHARED",
                "WORKLOAD_IDENTITY_VAULT_AUDIENCE_SHARED"}) {
            HashMap<String, String> env = env();
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
            putTag(env, "SHARED", vault.baseUrl(), "shared-role");
            env.remove(missing);

            Job job = job();
            assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                    .as(missing)
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessage("Vault dynamic credentials [SHARED]: " + missing + " is not set")
                    .satisfies(e -> assertThat(((DynamicCredentialsException) e).isRetryable()).isFalse());
        }
        assertThat(signerCalls).hasValue(0);
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void aBlankAuthPathUsesJwtAndABlankNamespaceSendsNoHeader() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
        env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH", " ");
        env.put("VAULT_NAMESPACE", "");
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
        putTag(env, "SHARED", vault.baseUrl(), "shared-role");
        env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH_SHARED", "");
        env.put("VAULT_NAMESPACE_SHARED", "  ");

        assertThat(service.generateDynamicCredentialsVault(job(), env, null))
                .containsEntry("VAULT_TOKEN", CLIENT_TOKEN)
                .containsEntry("VAULT_TOKEN_SHARED", CLIENT_TOKEN);

        vault.verify(2, postRequestedFor(urlEqualTo(LOGIN)).withoutHeader("X-Vault-Namespace"));
        assertThat(vault.getAllServeEvents()).hasSize(2);
    }

    @Test
    void slashesAroundTheAddressAndAuthPathAreIgnored() {
        vault.stubFor(post(urlEqualTo("/v1/auth/jwt-ops/login")).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = new HashMap<>();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_OPS", "true");
        putTag(env, "OPS", vault.baseUrl() + "//", "ops-role");
        env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH_OPS", "/jwt-ops/");

        assertThat(service.generateDynamicCredentialsVault(job(), env, null)).containsEntry("VAULT_TOKEN_OPS", CLIENT_TOKEN);
        assertThat(vault.getAllServeEvents()).hasSize(1);
    }

    @Test
    void anAddressWithABasePathKeepsIt() {
        vault.stubFor(post(urlEqualTo("/vault" + LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("VAULT_ADDR", vault.baseUrl() + "/vault/");

        assertThat(service.generateDynamicCredentialsVault(job(), env, null)).containsEntry("VAULT_TOKEN", CLIENT_TOKEN);
        assertThat(vault.getAllServeEvents()).hasSize(1);
    }

    @Test
    void anInvalidAddressOrAuthPathFailsBeforeAnyJwtOrLoginWithoutShowingIt() {
        AtomicInteger signerCalls = countSignerCalls();
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        Map<String, String> invalidAddresses = Map.of(
                "vault.example.com:8200", "VAULT_ADDR_SHARED must be an http or https URL",
                "ftp://user:secret@vault.example.com", "VAULT_ADDR_SHARED must be an http or https URL",
                "https://vault.example.com?secret=1", "VAULT_ADDR_SHARED must be an http or https URL",
                "https://user:secret@{vault}.example.com", "do not form a valid URL");
        invalidAddresses.forEach((address, message) -> {
            HashMap<String, String> env = env();
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "true");
            env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED", "true");
            putTag(env, "SHARED", address, "shared-role");

            Job job = job();
            assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                    .as(address)
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageStartingWith("Vault dynamic credentials [SHARED]: ")
                    .hasMessageContaining(message)
                    .hasMessageNotContaining("secret");
        });
        for (String authPath : new String[] {"jwt?x=1", "jwt#x", "jwt path"}) {
            HashMap<String, String> env = env();
            env.put("WORKLOAD_IDENTITY_VAULT_AUTH_PATH", authPath);

            Job job = job();
            assertThatThrownBy(() -> service.generateDynamicCredentialsVault(job, env, null))
                    .as(authPath)
                    .isInstanceOf(DynamicCredentialsException.class)
                    .hasMessageStartingWith("Vault dynamic credentials: ")
                    .hasMessageContaining("WORKLOAD_IDENTITY_VAULT_AUTH_PATH");
        }
        assertThat(signerCalls).hasValue(0);
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    @Test
    void theDefaultFlagSetToFalseWithoutTagsLogsInToNothing() {
        vault.stubFor(post(urlEqualTo(LOGIN)).willReturn(okJson(loginResponse(CLIENT_TOKEN))));
        HashMap<String, String> env = env();
        env.put("ENABLE_DYNAMIC_CREDENTIALS_VAULT", "false");

        assertThat(service.generateDynamicCredentialsVault(job(), env, null)).doesNotContainKey("VAULT_TOKEN");
        assertThat(vault.getAllServeEvents()).isEmpty();
    }

    // Counts the JWTs signed from here on (each one is a kms:Sign call when KMS signs).
    private AtomicInteger countSignerCalls() {
        DynamicCredentialSigner pem = service.signingProvider;
        AtomicInteger calls = new AtomicInteger();
        service.signingProvider = new DynamicCredentialSigner() {
            @Override
            public JWSSigner signer() throws JOSEException {
                calls.incrementAndGet();
                return pem.signer();
            }

            @Override
            public RSAPublicKey publicKey() {
                return pem.publicKey();
            }
        };
        return calls;
    }

    private static void putTag(HashMap<String, String> env, String tag, String address, String role) {
        env.put("VAULT_ADDR_" + tag, address);
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE_" + tag, role);
        env.put("WORKLOAD_IDENTITY_VAULT_AUDIENCE_" + tag, tag.toLowerCase() + ".example.com");
    }

    private static String audienceOfTheOnlyLogin(WireMockServer server, String path) throws Exception {
        List<LoggedRequest> requests = server.findAll(postRequestedFor(urlEqualTo(path)));
        assertThat(requests).hasSize(1);
        ObjectMapper mapper = new ObjectMapper();
        String jwt = mapper.readTree(requests.get(0).getBodyAsString()).path("jwt").asText();
        JsonNode audience = mapper.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1])).path("aud");
        return audience.isArray() ? audience.get(0).asText() : audience.asText();
    }

    private HashMap<String, String> env() {
        HashMap<String, String> env = new HashMap<>();
        env.put("WORKLOAD_IDENTITY_VAULT_AUDIENCE", "vault.example.com");
        env.put("VAULT_ADDR", vault.baseUrl());
        env.put("WORKLOAD_IDENTITY_VAULT_ROLE", "terrakube-role");
        return env;
    }

    private static Job job() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("org");
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("workspace");
        Job job = new Job();
        job.setId(1);
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        return job;
    }

    private static String loginResponse(String token) {
        return "{\"auth\": {\"client_token\": \"" + token + "\", \"lease_duration\": 3600}}";
    }

    private static long secondsSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000L;
    }
}
