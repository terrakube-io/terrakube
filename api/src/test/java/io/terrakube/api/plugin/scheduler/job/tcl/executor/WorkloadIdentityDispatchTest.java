package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jwt.SignedJWT;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.PersistentExecutorService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsProperties;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsService;
import io.terrakube.api.plugin.token.dynamic.PemDynamicCredentialSigner;
import io.terrakube.api.repository.AddressRepository;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.status;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Dispatches a step with really signed workload identity tokens to a stub executor: each phase gets a token that
 * names it, and the API writes none of them to its log, even at debug level.
 */
@ExtendWith(MockitoExtension.class)
class WorkloadIdentityDispatchTest {

    private static final List<String> CAPTURED_LOGGERS = List.of("io.terrakube", "org.springframework");

    @TempDir
    static Path tempDir;
    private static Path privateKeyFile;

    @Mock
    private VariableRepository variableRepository;
    @Mock
    private GlobalVarRepository globalVarRepository;
    @Mock
    private CollectionResolutionService collectionResolutionService;
    @Mock
    private AddressRepository addressRepository;
    @Mock
    private StepRepository stepRepository;
    @InjectMocks
    private ExecutorService executorService;

    private final Map<Logger, Level> originalLevels = new LinkedHashMap<>();
    private ListAppender<ILoggingEvent> logs;
    private WireMockServer executor;

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        privateKeyFile = tempDir.resolve("private.pem");
        Files.writeString(privateKeyFile, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes())
                        .encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----");
    }

    @BeforeEach
    void setUp() {
        executor = new WireMockServer(options().dynamicPort());
        executor.start();
        executor.stubFor(post(anyUrl()).willReturn(status(202)));

        DynamicCredentialsProperties properties = new DynamicCredentialsProperties();
        properties.setHostname("terrakube.example.com");
        properties.setKid("kid");
        properties.setTtl(30);
        properties.getRunPhase().setEnabled(true);
        DynamicCredentialsService credentials = new DynamicCredentialsService(properties);
        ReflectionTestUtils.setField(credentials, "signingProvider",
                new PemDynamicCredentialSigner("", privateKeyFile.toString()));
        executorService.dynamicCredentialsService = credentials;
        executorService.persistentExecutorService = new PersistentExecutorService(
                executor.baseUrl() + "/api/v1/terraform-rs", globalVarRepository, WebClient.builder(), "a".repeat(64));

        logs = new ListAppender<>();
        logs.start();
        for (String name : CAPTURED_LOGGERS) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            originalLevels.put(logger, logger.getLevel());
            logger.setLevel(Level.DEBUG);
            logger.addAppender(logs);
        }
    }

    @AfterEach
    void tearDown() {
        originalLevels.forEach((logger, level) -> {
            logger.detachAppender(logs);
            logger.setLevel(level);
        });
        executor.stop();
    }

    @ParameterizedTest
    @CsvSource({"terraformPlan,plan", "terraformApply,apply", "terraformDestroy,apply"})
    void eachPhaseGetsItsOwnTokensAndNoneReachTheLog(String flowType, String phase) throws Exception {
        Job job = job();
        when(variableRepository.findByWorkspace(job.getWorkspace())).thenReturn(Optional.of(List.of(
                env("ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE", "true"),
                env("TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE", "https://default.example"),
                env("TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE_KEYCLOAK", "https://keycloak.example"))));
        Flow flow = new Flow();
        flow.setType(flowType);
        flow.setStep(100);

        executorService.execute(job, "100", flow);

        var requests = executor.findAll(postRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        JsonNode sent = new ObjectMapper().readTree(requests.get(0).getBodyAsString()).get("environmentVariables");
        assertThat(sent.get("TERRAKUBE_RUN_PHASE").asText()).isEqualTo(phase);
        String defaultToken = sent.get("TERRAKUBE_WORKLOAD_IDENTITY_TOKEN").asText();
        String taggedToken = sent.get("TERRAKUBE_WORKLOAD_IDENTITY_TOKEN_KEYCLOAK").asText();
        assertClaims(defaultToken, "https://default.example", phase);
        assertClaims(taggedToken, "https://keycloak.example", phase);

        List<String> messages = List.copyOf(logs.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
        // The debug line that prints the whole dispatched context must be there, or the check below proves nothing.
        assertThat(messages).anyMatch(message -> message.startsWith("Sending Job"));
        for (String token : List.of(defaultToken, taggedToken)) {
            // The signature alone too, in case a log line shortens or splits the token.
            String signature = token.substring(token.lastIndexOf('.') + 1);
            assertThat(messages).noneMatch(message -> message.contains(token) || message.contains(signature));
        }
    }

    private static void assertClaims(String token, String audience, String phase) throws Exception {
        var claims = SignedJWT.parse(token).getJWTClaimsSet();
        assertThat(claims.getAudience()).containsExactly(audience);
        assertThat(claims.getSubject()).isEqualTo("organization:acme:workspace:network:run_phase:" + phase);
        assertThat(claims.getStringClaim("terrakube_run_phase")).isEqualTo(phase);
    }

    private static Variable env(String key, String value) {
        Variable variable = new Variable();
        variable.setKey(key);
        variable.setValue(value);
        variable.setCategory(Category.ENV);
        return variable;
    }

    private static Job job() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("acme");
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("network");
        workspace.setOrganization(organization);
        workspace.setBranch("main");
        workspace.setSource("https://example.com/network.git");
        workspace.setTerraformVersion("1.14.0");
        Job job = new Job();
        job.setId(42);
        job.setOrganization(organization);
        job.setWorkspace(workspace);
        return job;
    }
}
