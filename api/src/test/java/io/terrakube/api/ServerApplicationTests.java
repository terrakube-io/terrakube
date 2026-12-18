package io.terrakube.api;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.restassured.RestAssured;
import io.terrakube.api.plugin.json.DownloadReleasesService;
import io.terrakube.api.plugin.scheduler.ScheduleJob;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.ExecutorService;
import io.terrakube.api.plugin.security.encryption.EncryptionService;
import io.terrakube.api.plugin.token.pat.PatService;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsWebhookService;
import io.terrakube.api.plugin.vcs.provider.bitbucket.BitBucketWebhookService;
import io.terrakube.api.repository.*;
import net.minidev.json.JSONArray;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mock;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.ActiveProfiles;

import javax.crypto.SecretKey;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ActiveProfiles("test")
class ServerApplicationTests {

    @MockitoBean
    protected RedisTemplate<String, Object> redisTemplate;

    // Without this, ExecutorAvailabilityListener's @PostConstruct subscribe() forces the real
    // container to connect to Redis on every SpringBootTest context startup - CI has no Redis
    // service, so every test in this hierarchy would fail before this mock existed.
    @MockitoBean
    protected RedisMessageListenerContainer redisMessageListenerContainer;

    @MockitoBean
    protected DownloadReleasesService downloadReleasesService;

    @Mock
    protected ValueOperations<String, Object> valueOperations;

    public WireMockServer wireMockServer;

    @LocalServerPort
    int port;

    @Autowired
    BitBucketWebhookService bitBucketWebhookService;

    @Autowired
    AzDevOpsWebhookService azDevOpsWebhookService;

    @Autowired
    EncryptionService encryptionService;

    @Autowired
    JobRepository jobRepository;

    @Autowired
    StepRepository stepRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    OrganizationRepository organizationRepository;

    @Autowired
    TemplateRepository templateRepository;

    @Autowired
    ProjectRepository projectRepository;

    @Autowired
    ScheduleJob scheduleJob;

    @Autowired
    AgentRepository agentRepository;

    @Autowired
    TeamRepository teamRepository;

    @Value("${io.terrakube.token.pat}")
    private String base64Key;

    @Value("${io.terrakube.token.internal}")
    private String base64KeyInternal;

    @Autowired
    PatService patService;

    @Autowired
    TclService tclService;

    @Autowired
    VcsRepository vcsRepository;

    @Autowired
    VariableRepository variableRepository;

    @Autowired
    Scheduler scheduler;

    private static final String ISSUER = "Terrakube";
    private static final String ISSUER_INTERNAL = "TerrakubeInternal";

    @BeforeAll
    public void setUp() {
        RestAssured.port = port;
        wireMockServer = new WireMockServer(options().dynamicPort());
        wireMockServer.start();
        // Ensure WireMock static client points to the dynamically started server
        WireMock.configureFor("localhost", wireMockServer.port());
    }


    private boolean resumeSchedulerAfterTest;

    /**
     * Puts Quartz in standby and waits for running jobs to finish. Scheduled jobs left by earlier
     * tests call the shared Redis mocks, and Mockito stubbing is not thread-safe: a job hitting a
     * mock mid-stubbing steals or breaks the stub. Call from @BeforeEach, undo with {@link #resumeScheduler()}.
     */
    protected void pauseScheduler() throws SchedulerException {
        // |=: a second pause before resume must not forget that the first one owes a resume.
        resumeSchedulerAfterTest |= scheduler.isStarted() && !scheduler.isInStandbyMode();
        scheduler.standby();
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> scheduler.getCurrentlyExecutingJobs().isEmpty());
        } catch (RuntimeException e) {
            // The Spring context is shared across classes: leaving Quartz in standby here would stall
            // every later test that needs a job to progress, far from the cause.
            resumeScheduler();
            throw e;
        }
    }

    protected void resumeScheduler() throws SchedulerException {
        if (resumeSchedulerAfterTest) {
            resumeSchedulerAfterTest = false;
            scheduler.start();
        }
    }

    @AfterAll
    public void stopServer() {
        wireMockServer.stop();
    }

    public String generatePAT(String... activeGroups) {
        JSONArray groups = new JSONArray();
        for (String group : activeGroups)
            groups.appendElement(group);

        String jws = patService.createToken(
                1,
                "Terrakube Test",
                "Terrakube Test",
                "test@terrakube.io",
                groups
        );
        return jws;
    }

    public String generateSystemToken() {
        return generateSystemToken(new HashMap<>());
    }

    /**
     * An executor service token that names no job. The executor does not send one any more
     * (GHSA-jh8m-j8wq-fx4j) and it reaches nothing; tests use it to show that.
     */
    public String generateExecutorToken() {
        return generateSystemToken("TerrakubeInternal (EXECUTOR)", new HashMap<>());
    }

    /** A running job in a workspace, for a test that acts as the executor of that job. */
    public io.terrakube.api.rs.job.Job newRunningJob(String organizationId, String workspaceId) {
        io.terrakube.api.rs.job.Job job = new io.terrakube.api.rs.job.Job();
        job.setOrganization(organizationRepository.findById(UUID.fromString(organizationId)).orElseThrow());
        job.setWorkspace(workspaceRepository.findById(UUID.fromString(workspaceId)).orElseThrow());
        job.setStatus(io.terrakube.api.rs.job.JobStatus.running);
        return jobRepository.saveAndFlush(job);
    }

    /** What the executor daemon sends for a job: a token that reaches that job, its workspace and its organization. */
    public String generateExecutorToken(int jobId) {
        return generateSystemToken("TerrakubeInternal (EXECUTOR)", new HashMap<>(Map.of("jobId", String.valueOf(jobId))));
    }

    /** What the executor daemon sends when it reports on one step of a job. */
    public String generateExecutorToken(int jobId, Object stepId) {
        return generateSystemToken("TerrakubeInternal (EXECUTOR)",
                new HashMap<>(Map.of("jobId", String.valueOf(jobId), "stepId", String.valueOf(stepId))));
    }

    public String generateRegistryToken() {
        return generateSystemToken("TerrakubeInternal (REGISTRY)", new HashMap<>());
    }

    public String generateSystemToken(Map<String, Object> extraClaims) {
        String subject = (String) extraClaims.getOrDefault("sub", "TerrakubeInternal (EXECUTOR)");
        return generateSystemToken(subject, extraClaims);
    }

    public String generateSystemToken(String subject, Map<String, Object> extraClaims) {
        SecretKey key = Keys.hmacShaKeyFor(Decoders.BASE64URL.decode(this.base64KeyInternal));

        var builder = Jwts.builder()
                .setIssuer(ISSUER_INTERNAL)
                .setSubject(subject)
                .setAudience(ISSUER_INTERNAL)
                .setId(UUID.randomUUID().toString())
                .claim("email", "test@terrakube.io")
                .claim("email_verified", true)
                .claim("name", "Terrakube Test")
                .setIssuedAt(Date.from(Instant.now()))
                .setExpiration(Date.from(Instant.now().plus(1, ChronoUnit.DAYS)));

        extraClaims.forEach((keyClaim, value) -> {
            builder.claim(keyClaim, value);
        });

        return builder.signWith(key).compact();
    }

    @Test
    void contextLoads() {
    }

}
