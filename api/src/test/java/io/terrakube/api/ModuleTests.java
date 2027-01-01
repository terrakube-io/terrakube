package io.terrakube.api;

import io.terrakube.api.plugin.scheduler.module.ModuleRefreshLease;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.rs.module.Module;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class ModuleTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "f5365c9e-bc11-4781-b649-45a281ccdd4a";
    private static final Date LEASE = Date.from(Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(1, ChronoUnit.DAYS));

    @Autowired
    ModuleRepository moduleRepository;

    @Autowired
    ModuleRefreshTransactions moduleRefreshTransactions;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    /** A module of the demo organization that the poller has claimed with LEASE. */
    private UUID claimedModule() {
        return claimedModule(new ModuleRefreshLease(LEASE));
    }

    private UUID claimedModule(ModuleRefreshLease lease) {
        Module module = new Module();
        module.setName("claimed-" + UUID.randomUUID().toString().substring(0, 8));
        module.setProvider("aws");
        module.setSource("https://git.example.test/acme/network.git");
        module.setOrganization(organizationRepository.findById(UUID.fromString(ORGANIZATION_ID)).orElseThrow());
        UUID id = moduleRepository.save(module).getId();
        assertThat(moduleRefreshTransactions.claim(id, lease, new Date())).isTrue();
        return id;
    }

    private int patchModule(UUID id, String attributes) {
        return given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\"data\": {\"type\": \"module\", \"id\": \"" + id + "\", \"attributes\": " + attributes + "}}")
                .when()
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/module/" + id)
                .then()
                .log().ifValidationFails()
                .extract().statusCode();
    }

    @Test
    void searchModuleAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module/4e92ff1e-9937-400f-848d-f0ea367927bf")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("kubernetes-engine"))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void createModuleAsOrgMember() throws SchedulerException {
        String moduleId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"module\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"terrakube-storage\",\n" +
                        "      \"description\": \"Terrakube Storage Module\",\n" +
                        "      \"provider\": \"azurerm\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-cloud-storage.git\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("terrakube-storage"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        // No job per module any more: a new module is due at once (NULL next_refresh) for the poller.
        assertThat(scheduler.getJobDetail(new JobKey("TerrakubeV2_ModuleRefresh_" + moduleId))).isNull();
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/" + ORGANIZATION_ID + "/module/" + moduleId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.OK.value())
                .body("data.attributes.nextRefresh", Matchers.nullValue())
                .body("data.attributes.refreshRevision", IsEqual.equalTo(0))
                .body("data.attributes", Matchers.not(Matchers.hasKey("normalizedSource")));
        assertThat(moduleRepository.findById(UUID.fromString(moduleId)).orElseThrow().getNormalizedSource())
                .isEqualTo(RepoUrlNormalizer.lookupKey("https://github.com/terrakube-io/terraform-azurerm-terrakube-cloud-storage"));
    }

    @Test
    void patchOfSourceMakesAClaimedModuleDue() {
        var oldLease = new ModuleRefreshLease(LEASE);
        UUID id = claimedModule(oldLease);

        assertThat(patchModule(id, "{\"source\": \"https://git.example.test/acme/network-v2.git\"}"))
                .isEqualTo(HttpStatus.NO_CONTENT.value());

        Module stored = moduleRepository.findById(id).orElseThrow();
        assertThat(stored.getNextRefresh()).isNull();
        assertThat(stored.getRefreshClaimId()).isNull();
        moduleRefreshTransactions.recordFailure(id, oldLease, "old repository");
        assertThat(moduleRepository.findById(id).orElseThrow().getLastRefreshError()).isNull();
        assertThat(stored.getNormalizedSource())
                .isEqualTo(RepoUrlNormalizer.lookupKey("https://git.example.test/acme/network-v2"));
    }

    @Test
    void rejectedSourceChangeKeepsTheClaim() {
        var lease = new ModuleRefreshLease(LEASE);
        UUID id = claimedModule(lease);

        assertThat(patchModule(id, "{\"source\":\"https://git.example.test/acme/new.git\",\"provider\":\"not-valid\"}"))
                .isEqualTo(HttpStatus.BAD_REQUEST.value());

        Module stored = moduleRepository.findById(id).orElseThrow();
        assertThat(stored.getSource()).isEqualTo("https://git.example.test/acme/network.git");
        assertThat(stored.getNextRefresh().getTime()).isEqualTo(LEASE.getTime());
        assertThat(stored.getRefreshClaimId()).isEqualTo(lease.id());
    }

    @Test
    void savingADescriptionRepairsSourcesWrittenByAnOlderReplica(@Autowired JdbcTemplate jdbc) {
        for (String oldKey : new String[] {null, RepoUrlNormalizer.sourceLookupKey("https://git.example.test/old")}) {
            UUID id = claimedModule();
            String source = "https://git.example.test/acme/" + id;
            // Simulate an insert or a move by an old replica after the migration was recorded.
            jdbc.update("UPDATE module SET source = ?, normalized_source = ?, description = ? WHERE id = ?",
                    source + ".git", oldKey, "Original", id.toString());
            String key = RepoUrlNormalizer.lookupKey(source);
            assertThat(moduleRepository.findTagTargets(key)).isEmpty();

            assertThat(patchModule(id, "{\"description\":\"Temporary description\"}"))
                    .isEqualTo(HttpStatus.NO_CONTENT.value());
            assertThat(moduleRepository.findTagTargets(key)).extracting(row -> row[0]).containsExactly(id);
            assertThat(patchModule(id, "{\"description\":\"Original\"}")).isEqualTo(HttpStatus.NO_CONTENT.value());
            assertThat(moduleRefreshTransactions.markDueBySource(source, "v1.0.0")).isOne();
            Module stored = moduleRepository.findById(id).orElseThrow();
            assertThat(stored.getDescription()).isEqualTo("Original");
            assertThat(stored.getSource()).isEqualTo(source + ".git");
        }
    }

    @Test
    void patchOfDescriptionKeepsTheLease() {
        UUID id = claimedModule();

        assertThat(patchModule(id, "{\"description\": \"Network module\"}")).isEqualTo(HttpStatus.NO_CONTENT.value());

        Module stored = moduleRepository.findById(id).orElseThrow();
        assertThat(stored.getDescription()).isEqualTo("Network module");
        assertThat(stored.getNextRefresh().getTime()).isEqualTo(LEASE.getTime());
    }

    @Test
    void clientCannotSetRefreshState() {
        UUID id = claimedModule();

        assertThat(patchModule(id, "{\"lastRefreshError\": \"forged\"}")).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(patchModule(id, "{\"refreshRevision\": 42}")).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(patchModule(id, "{\"nextRefresh\": null}")).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(patchModule(id, "{\"refreshClaimId\": null}")).isEqualTo(HttpStatus.NOT_FOUND.value());

        given().header("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when().get("/api/v1/organization/" + ORGANIZATION_ID + "/module/" + id)
                .then().statusCode(200).body("data.attributes", Matchers.not(Matchers.hasKey("refreshClaimId")));

        assertThat(moduleRepository.findById(id).orElseThrow().getLastRefreshError()).isNull();
    }

    @Test
    void createDuplicateModuleIsRejectedWithConflict() {
        String body = "{\n" +
                "  \"data\": {\n" +
                "    \"type\": \"module\",\n" +
                "    \"attributes\": {\n" +
                "      \"name\": \"terrakube-storage-dup\",\n" +
                "      \"description\": \"Terrakube Storage Module\",\n" +
                "      \"provider\": \"azurerm\",\n" +
                "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-cloud-storage.git\"\n" +
                "    }\n" +
                "  }\n" +
                "}";

        String moduleId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(body)
                .when()
                .post("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module")
                .then()
                .assertThat()
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");

        // Wait for the first module to be durably committed and queryable before attempting the
        // second create - this models the real reported scenario (two sequential, spaced-out create
        // attempts), not a genuinely concurrent race.
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module/" + moduleId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.OK.value());

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(body)
                .when()
                .post("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].detail", org.hamcrest.Matchers.containsString("already exists"));
    }

    @Test
    void createModuleWithInvalidSystemIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"module\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"terrakube-storage-ecs\",\n" +
                        "      \"description\": \"Terrakube Storage Module\",\n" +
                        "      \"provider\": \"aws-ecs\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-cloud-storage.git\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void updateModuleWithInvalidSystemIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"module\",\n" +
                        "    \"id\": \"4e92ff1e-9937-400f-848d-f0ea367927bf\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"provider\": \"aws-ecs\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .patch("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module/4e92ff1e-9937-400f-848d-f0ea367927bf")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void searchModuleAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module/4e92ff1e-9937-400f-848d-f0ea367927bf")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void createModuleAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"module\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"terrakube-storage-fake\",\n" +
                        "      \"description\": \"Terrakube Storage Module\",\n" +
                        "      \"provider\": \"azurerm\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-cloud-storage.git\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/f5365c9e-bc11-4781-b649-45a281ccdd4a/module")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }
}
