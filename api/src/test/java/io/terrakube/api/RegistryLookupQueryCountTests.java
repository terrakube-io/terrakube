package io.terrakube.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.announcement.PublicAnnouncementCacheService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshPoller;
import io.terrakube.api.plugin.token.login.CliAuthSessionCleanupTask;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsPollingService;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.repository.ProviderImplementationRepository;
import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

// The registry asks the API for every provider version with its platforms, and for every module version, on each
// `terraform init`. The number of statements must not grow with the number of versions.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.quartz.auto-startup=false")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RegistryLookupQueryCountTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "f5365c9e-bc11-4781-b649-45a281ccdd4a";
    private static final String ORGANIZATION_NAME = "gcp";

    // Hibernate statistics are SessionFactory-wide, so background SQL must not affect the counts.
    @MockitoBean
    private PublicAnnouncementCacheService publicAnnouncementCacheService;
    @MockitoBean
    private ModuleRefreshPoller moduleRefreshPoller;
    @MockitoBean
    private StringRedisTemplate changeRedis;
    @MockitoBean
    private CliAuthSessionCleanupTask cliAuthSessionCleanupTask;
    @MockitoBean
    private AzDevOpsPollingService azDevOpsPollingService;

    // Same shape as the registry version queries.
    private static final String PROVIDER_VERSIONS = """
            { organization(filter: "name==%s") { edges { node { id name
              provider(filter: "name==%s") { edges { node { id name
                version(filter: "status!=removed") { edges { node { id versionNumber protocols
                  implementation { edges { node { id os arch } } } } } } } } } } } } }""";
    private static final String MODULE_VERSIONS = """
            { organization(filter: "name==%s") { edges { node { id name
              module(filter: "name==%s;provider==%s") { edges { node { id name provider
                version(filter: "status!=removed") { edges { node { id version } } } } } } } } } }""";

    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    ProviderRepository providerRepository;
    @Autowired
    ProviderVersionRepository providerVersionRepository;
    @Autowired
    ProviderImplementationRepository providerImplementationRepository;
    @Autowired
    ModuleRepository moduleRepository;
    @Autowired
    ModuleVersionRepository moduleVersionRepository;

    private final List<Provider> providers = new ArrayList<>();
    private final List<Module> modules = new ArrayList<>();


    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @AfterEach
    void cleanup() {
        for (Provider provider : providers) {
            for (Version version : providerVersionRepository.findAllByProviderId(provider.getId())) {
                providerImplementationRepository.deleteAll(providerImplementationRepository.findAllByVersionId(version.getId()));
                providerVersionRepository.delete(version);
            }
            providerRepository.delete(provider);
        }
        for (Module module : modules) {
            moduleVersionRepository.deleteAll(moduleVersionRepository.findAllByModuleId(module.getId()));
            moduleRepository.delete(module);
        }
    }

    private Organization organization() {
        return organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow();
    }

    private String seedProvider(int versions) {
        Provider provider = new Provider();
        provider.setName("mirror-batch-" + versions);
        provider.setOrganization(organization());
        provider = providerRepository.save(provider);
        providers.add(provider);
        for (int v = 0; v < versions; v++) {
            Version version = new Version();
            version.setProvider(provider);
            version.setVersionNumber("1.0." + v);
            version.setProtocols("5.0");
            version = providerVersionRepository.save(version);
            for (String os : List.of("linux", "darwin", "windows")) {
                Implementation implementation = new Implementation();
                implementation.setVersion(version);
                implementation.setOs(os);
                implementation.setArch("amd64");
                implementation.setFilename("terraform-provider-batch_1.0." + v + "_" + os + "_amd64.zip");
                implementation.setDownloadUrl("https://example.com/download");
                implementation.setShasumsUrl("https://example.com/shasums");
                implementation.setShasumsSignatureUrl("https://example.com/shasums.sig");
                implementation.setShasum("0000");
                implementation.setKeyId("KEY");
                implementation.setTrustSignature("");
                implementation.setSource("example");
                implementation.setSourceUrl("https://example.com");
                providerImplementationRepository.save(implementation);
            }
        }
        return provider.getName();
    }

    private String seedModule(int versions) {
        Module module = new Module();
        module.setName("module-batch-" + versions);
        module.setProvider("aws");
        module.setSource("https://git.example.test/acme/batch.git");
        module.setOrganization(organization());
        // Not due, so the refresh poller leaves it alone while statements are counted.
        module.setNextRefresh(new Date(System.currentTimeMillis() + 86_400_000L));
        module = moduleRepository.save(module);
        modules.add(module);
        var rows = new ArrayList<ModuleVersion>();
        for (int v = 0; v < versions; v++) {
            ModuleVersion version = new ModuleVersion();
            version.setModule(module);
            version.setVersion("1.0." + v);
            version.setCommit("a".repeat(40));
            version.setGitTag("v1.0." + v);
            rows.add(version);
        }
        moduleVersionRepository.saveAllAndFlush(rows);
        return module.getName();
    }

    private record Counts(long statements, long implementationFetches) {
    }

    private Counts count(String query, String versionsPath, int versions) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            given()
                    .headers("Authorization", "Bearer " + generateRegistryToken())
                    .contentType("application/json")
                    .body(Map.of("query", query))
                    .when()
                    .post("/graphql/api/v1")
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.OK.value())
                    .body("$", not(hasKey("errors")))
                    .body(versionsPath, hasSize(versions));
            return new Counts(statistics.getPrepareStatementCount(), statistics
                    .getCollectionStatistics(Version.class.getName() + ".implementation").getFetchCount());
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    void registryChangePollingAddsNoSqlBeyondAuthentication() {
        doReturn(List.of()).when(changeRedis).execute(any(RedisScript.class), anyList(), anyString(), anyString());
        String bearer = "Bearer " + generateRegistryToken();
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            // The existing JWT resolver checks federation before selecting the internal decoder.
            // An invalid cursor exercises that same path without reaching the feed.
            given().header("Authorization", bearer).queryParam("after", "invalid")
                    .get("/internal/v1/registry-changes").then().statusCode(400);
            long authentication = statistics.getPrepareStatementCount();
            statistics.clear();
            given().header("Authorization", bearer)
                    .get("/internal/v1/registry-changes").then().statusCode(200);
            assertEquals(authentication, statistics.getPrepareStatementCount());
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    void providerVersionsQueryDoesNotGrowWithVersionCount() {
        String path = "data.organization.edges[0].node.provider.edges[0].node.version.edges";
        Counts five = count(PROVIDER_VERSIONS.formatted(ORGANIZATION_NAME, seedProvider(5)), path, 5);
        Counts twenty = count(PROVIDER_VERSIONS.formatted(ORGANIZATION_NAME, seedProvider(20)), path, 20);

        assertTrue(twenty.statements() - five.statements() <= 2,
                "5 versions ran " + five.statements() + " statements, 20 versions ran " + twenty.statements());
        assertTrue(twenty.implementationFetches() <= 1,
                "implementation collections fetched one by one: " + twenty.implementationFetches());
    }

    @Test
    void moduleVersionsQueryDoesNotGrowWithVersionCount() {
        String path = "data.organization.edges[0].node.module.edges[0].node.version.edges";
        Counts five = count(MODULE_VERSIONS.formatted(ORGANIZATION_NAME, seedModule(5), "aws"), path, 5);
        Counts twenty = count(MODULE_VERSIONS.formatted(ORGANIZATION_NAME, seedModule(20), "aws"), path, 20);

        assertTrue(twenty.statements() - five.statements() <= 2,
                "5 versions ran " + five.statements() + " statements, 20 versions ran " + twenty.statements());
    }

    private static final String PUBLISHER = """
            query ($organizationFilter: String, $moduleFilter: String, $after: StringOrInt!) {
              organization(filter: $organizationFilter) { edges { node {
                id name
                module(filter: $moduleFilter) { edges { node {
                  id name provider
                  version(filter: "status!=removed", sort: "id", first: 500, after: $after) {
                    pageInfo { totalRecords }
                    edges { node { id version } }
                  }
                } } }
              } } }
            }
            """;

    private static final String TOTAL = "pageInfo { totalRecords }";
    private static final String SHARED = """
            query ($owner: String, $module: String, $release: String, $grant: String,
                   $grantAfter: StringOrInt!, $grantLimit: StringOrInt!, $after: StringOrInt!) {
              organization(filter: $owner) { edges { node {
                id name
                module(filter: $module) { edges { node {
                  id name provider tagPrefix folder
                  share(filter: $grant, sort: "id", first: $grantLimit, after: $grantAfter) {
                    %s
                    edges { node { id consumerId } }
                  }
                  version(filter: $release, sort: "id", first: 500, after: $after) {
                    %s
                    edges { node { id version status gitTag commit } }
                  }
                } } }
              } } }
            }
            """;

    private static final String TAG = """
            query ($organizationFilter: String, $moduleFilter: String, $versionFilter: String) {
              organization(filter: $organizationFilter) { edges { node {
                id module(filter: $moduleFilter) { edges { node {
                  id version(filter: $versionFilter) { edges { node { id version gitTag } } }
                } } }
              } } }
            }
            """;

    @Test
    void pagesAreCompleteAndUseBoundedSqlEvenWhenTheModuleHasThousandsOfVersions() throws Exception {
        String name = seedModule(2005);
        UUID id = modules.getLast().getId();
        var consumer = new Organization();
        consumer.setName("batch-" + UUID.randomUUID().toString().substring(0, 8));
        consumer = organizationRepository.save(consumer);
        String grant = UUID.randomUUID().toString();
        try {
            jdbc.update("insert into module_share (id, module_id, consumer_id) values (?, ?, ?)",
                    grant, id.toString(), consumer.getId().toString());
            String owner = "name==" + ORGANIZATION_NAME;
            String module = "name==" + name + ";provider==aws";
            var seen = new HashSet<String>();
            var shared = new HashMap<>(Map.of("owner", owner, "module", module, "release", "status!=removed",
                    "grant", "id=isnull=false", "grantAfter", "0", "grantLimit", "500"));
            for (int offset = 0; offset <= 2000; offset += 500) {
                String after = Integer.toString(offset);
                var page = modulePage(PUBLISHER, Map.of("organizationFilter", owner, "moduleFilter", module, "after", after));
                if (offset != 0) {
                    shared.put("grant", "id==" + grant);
                    shared.put("grantLimit", "1");
                }
                shared.put("after", after);
                var granted = modulePage(SHARED.formatted(offset == 0 ? TOTAL : "", TOTAL), shared);
                assertEquals(2005, page.at("/version/pageInfo/totalRecords").asInt());
                assertEquals(2005, granted.at("/version/pageInfo/totalRecords").asInt());
                if (offset == 0) {
                    assertEquals(1, granted.at("/share/pageInfo/totalRecords").asInt());
                }
                assertEquals(grant, granted.at("/share/edges/0/node/id").asText());
                var versions = page.at("/version/edges");
                assertEquals(Math.min(500, 2005 - offset), versions.size());
                assertEquals(versions.size(), granted.at("/version/edges").size());
                for (int i = 0; i < versions.size(); i++) {
                    String version = versions.get(i).at("/node/version").asText();
                    assertTrue(seen.add(version), "Duplicate module version " + version);
                    assertEquals(version, granted.at("/version/edges/" + i + "/node/version").asText());
                }
            }
            assertEquals(2005, seen.size());

            shared.put("grant", "consumerId==" + consumer.getId());
            shared.put("after", "0");
            shared.put("release", "version==1.0.2004;status!=removed");
            var exact = modulePage(SHARED.formatted("", ""), shared);
            assertEquals(1, exact.at("/version/edges").size());
            assertEquals(grant, exact.at("/share/edges/0/node/id").asText());
            var tag = modulePage(TAG, Map.of("organizationFilter", "id==" + ORGANIZATION_ID,
                    "moduleFilter", "id==" + id, "versionFilter", "version==1.0.2004"));
            assertEquals(1, tag.at("/version/edges").size());
            assertEquals("v1.0.2004", tag.at("/version/edges/0/node/gitTag").asText());
        } finally {
            organizationRepository.delete(consumer);
        }
    }

    private JsonNode modulePage(String query, Map<String, String> variables) throws Exception {
        String token = generateRegistryToken();
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            var response = given().headers("Authorization", "Bearer " + token).contentType("application/json")
                    .body(Map.of("query", query, "variables", variables)).post("/graphql/api/v1");
            assertEquals(200, response.statusCode());
            var body = new ObjectMapper().readTree(response.asByteArray());
            assertTrue(!body.has("errors"), () -> body.path("errors").toString());
            long statements = statistics.getPrepareStatementCount();
            assertTrue(statements <= 7, "A single registry page ran " + statements + " SQL statements");
            return body.at("/data/organization/edges/0/node/module/edges/0/node");
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }
}
