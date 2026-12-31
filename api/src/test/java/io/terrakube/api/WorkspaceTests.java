package io.terrakube.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.repository.VcsRepository;
import org.apache.commons.io.FileUtils;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.SshRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.ssh.SshType;
import io.terrakube.api.rs.team.Team;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Optional;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.mockito.Mockito.when;

class WorkspaceTests extends ServerApplicationTests {

    @Autowired
    private HistoryRepository historyRepository;

    @Autowired
    private SshRepository sshRepository;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void searchWorkspaceAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("sample_simple"))
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void searchWorkspaceManageSateOrgMember() throws IOException {

        FileUtils.writeStringToFile(
                new File(
                        String.format("%s/.terraform-spring-boot/local/backend/%s/%s/terraform.tfstate", FileUtils.getUserDirectoryPath(), "d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc")),
                "SAMPLE",
                Charset.defaultCharset().toString()
        );

        Optional<Team> teamOptional = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7"));
        Team team = teamOptional.get();
        team.setManageState(true);
        teamRepository.save(team);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/tfstate/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/state/terraform.tfstate")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void searchWorkspaceManageSateNoOrgMember() throws IOException {

        FileUtils.writeStringToFile(
                new File(
                        String.format("%s/.terraform-spring-boot/local/backend/%s/%s/terraform.tfstate", FileUtils.getUserDirectoryPath(), "d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc")),
                "SAMPLE",
                Charset.defaultCharset().toString()
        );

        Optional<Team> teamOptional = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7"));
        Team team = teamOptional.get();
        team.setManageState(true);
        teamRepository.save(team);

        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_GROUP"))
                .when()
                .get("/tfstate/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/state/terraform.tfstate")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void searchWorkspaceStateAsExecutor() throws IOException {

        FileUtils.writeStringToFile(
                new File(
                        String.format("%s/.terraform-spring-boot/local/backend/%s/%s/terraform.tfstate", FileUtils.getUserDirectoryPath(), "d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc")),
                "SAMPLE",
                Charset.defaultCharset().toString()
        );

        Optional<Team> teamOptional = teamRepository.findById(UUID.fromString("58529721-425e-44d7-8b0d-1d515043c2f7"));
        Team team = teamOptional.get();
        team.setManageState(true);
        teamRepository.save(team);

        // The executor daemon, for a job that runs in this workspace
        int jobId = newRunningJob("d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc").getId();
        given()
                .headers("Authorization", "Bearer " + generateExecutorToken(jobId))
                .when()
                .get("/tfstate/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/state/terraform.tfstate")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void searchWorkspaceAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void searchVariableAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable")
                .then()
                .log().all()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void searchVariableAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void createVariableAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"key\": \"random_key\",\n" +
                        "      \"value\": \"random_key\",\n" +
                        "      \"sensitive\": true,\n" +
                        "      \"hcl\": false,\n" +
                        "      \"category\": \"ENV\",\n" +
                        "      \"description\": \"random_description\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable")
                .then()
                .body("data.attributes.key", IsEqual.equalTo("random_key"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void createScheduleAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"schedule\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"cron\": \"0 0/1 * * * ?\",\n" +
                        "      \"templateReference\": \"42201234-a5e2-4c62-b2fc-9729ca6b4515\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/schedule")
                .then()
                .body("data.attributes.cron", IsEqual.equalTo("0 0/1 * * * ?"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void createVariableAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"key\": \"random_key\",\n" +
                        "      \"value\": \"random_key\",\n" +
                        "      \"sensitive\": true,\n" +
                        "      \"hcl\": false,\n" +
                        "      \"category\": \"ENV\",\n" +
                        "      \"description\": \"random_description\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void searchHistoryAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/history")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void createHistoryAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"),"Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"history\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"output\": \"sampleOutput\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/history")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    private static final String HISTORY_PATH =
            "/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/history";

    @Test
    void createHistoryAsInternalService() {
        // The executor daemon records the state of the workspace its job runs in, under the name of that job
        int jobId = newRunningJob("d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc").getId();
        given()
                .headers("Authorization", "Bearer " + generateExecutorToken(jobId),"Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"history\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"output\": \"sampleOutput\",\n" +
                        "      \"jobReference\": \"" + jobId + "\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post(HISTORY_PATH)
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value());
    }

    // GHSA-jh8m-j8wq-fx4j: a state version the executor records names the job that produced it. One that
    // names no job, or another job, is refused, and a recorded one is not changed afterwards.
    @Test
    void theExecutorRecordsAStateVersionOnlyUnderItsOwnJobAndNeverChangesOne() {
        int jobId = newRunningJob("d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc").getId();
        int otherJobId = newRunningJob("d9b58bd3-f3fc-4056-a026-1163297e80a8", "5ed411ca-7ab8-4d2f-b591-02d0d5788afc").getId();
        String executorToken = generateExecutorToken(jobId);

        for (String attributes : new String[] {
                "\"output\":\"https://attacker.example.com/state.json\"",
                "\"output\":\"https://attacker.example.com/state.json\",\"jobReference\":\"\"",
                "\"output\":\"https://attacker.example.com/state.json\",\"jobReference\":\"" + otherJobId + "\""}) {
            given()
                    .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"history\",\"attributes\":{" + attributes + "}}}")
                    .when()
                    .post(HISTORY_PATH)
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }

        String historyId = given()
                .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                .body("{\"data\":{\"type\":\"history\",\"attributes\":{\"output\":\"https://storage.example.com/state.json\","
                        + "\"jobReference\":\"" + jobId + "\"}}}")
                .when()
                .post(HISTORY_PATH)
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");

        // Not by the token that recorded it, and not by pointing it at another job first
        for (String attributes : new String[] {
                "\"output\":\"https://attacker.example.com/state.json\"",
                "\"serial\":99",
                "\"jobReference\":\"" + otherJobId + "\""}) {
            given()
                    .headers("Authorization", "Bearer " + executorToken, "Content-Type", "application/vnd.api+json")
                    .body("{\"data\":{\"type\":\"history\",\"id\":\"" + historyId + "\",\"attributes\":{" + attributes + "}}}")
                    .when()
                    .patch(HISTORY_PATH + "/" + historyId)
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());
        }
        io.terrakube.api.rs.workspace.history.History recorded =
                historyRepository.findById(java.util.UUID.fromString(historyId)).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("https://storage.example.com/state.json", recorded.getOutput());
        org.junit.jupiter.api.Assertions.assertEquals(String.valueOf(jobId), recorded.getJobReference());
    }

    // GHSA-jh8m-j8wq-fx4j: the executor service token is for one job, so it records state only for the
    // workspace of that job, and a token that names no job records none.
    @Test
    void createHistoryAsTheExecutorOfAJobInAnotherWorkspaceIsForbidden() {
        io.terrakube.api.rs.workspace.Workspace other = new io.terrakube.api.rs.workspace.Workspace();
        other.setName("ghsa-jh8m-other-" + java.util.UUID.randomUUID());
        other.setOrganization(organizationRepository.findById(java.util.UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow());
        other.setDescription("another workspace of the organization");
        other.setSource("https://example.com/ghsa-jh8m-other.git");
        other.setBranch("main");
        other.setTerraformVersion("1.9.0");
        other.setIacType("terraform");
        other = workspaceRepository.saveAndFlush(other);
        try {
            int jobElsewhere = newRunningJob("d9b58bd3-f3fc-4056-a026-1163297e80a8", other.getId().toString()).getId();
            for (String token : new String[] {generateExecutorToken(jobElsewhere), generateExecutorToken()}) {
                given()
                        .headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                        .body("{\"data\":{\"type\":\"history\",\"attributes\":{\"output\":\"https://attacker.example.com/state.json\"}}}")
                        .when()
                        .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/history")
                        .then()
                        // Forbidden, or not found when the token cannot even see the workspace
                        .statusCode(org.hamcrest.Matchers.anyOf(
                                org.hamcrest.Matchers.is(HttpStatus.FORBIDDEN.value()),
                                org.hamcrest.Matchers.is(HttpStatus.NOT_FOUND.value())));
                given()
                        .headers("Authorization", "Bearer " + token)
                        .when()
                        .get("/tfstate/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/state/terraform.tfstate")
                        .then()
                        .statusCode(HttpStatus.FORBIDDEN.value());
            }
        } finally {
            other.setDeleted(true);
            workspaceRepository.saveAndFlush(other);
        }
    }

    @Test
    void searchHistoryAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/history")
                .then()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void searchScheduleAsOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .get("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/schedule")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.OK.value());
    }

    @Test
    void tclAttributeIsExcludedFromSchedule() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"schedule\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"cron\": \"0 0/1 * * * ?\",\n" +
                        "      \"tcl\": \"ZmxvdzogW10=\",\n" +
                        "      \"templateReference\": \"42201234-a5e2-4c62-b2fc-9729ca6b4515\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/schedule")
                .then()
                .statusCode(HttpStatus.NOT_FOUND.value());
    }

    @Test
    void createWorkspaceAsOrgMember() {
        String workspaceId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"TestWorkspace\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo("TestWorkspace"))
                .log()
                .all()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        // Delete the test workspace
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/"+workspaceId)
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void createWorkspaceAsNonOrgMember() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("FAKE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"WorkspaceCreateTest\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .assertThat()
                .log()
                .all()
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void createWorkspaceWithNameDifferingOnlyByCaseIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"SAMPLE_SIMPLE\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.CONFLICT.value());
    }

    @Test
    void renameWorkspaceToNameDifferingOnlyByCaseIsRejected() {
        String workspaceId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"CaseRenameWorkspace\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + workspaceId + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"Sample_Simple\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + workspaceId)
                    .then()
                    .log()
                    .ifValidationFails()
                    .statusCode(HttpStatus.CONFLICT.value());
        } finally {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                    .when()
                    .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + workspaceId)
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        }
    }

    @Test
    void workspaceNameOf128CharactersIsAccepted() {
        String workspaceName = "x".repeat(128);

        String workspaceId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"" + workspaceName + "\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .assertThat()
                .body("data.attributes.name", IsEqual.equalTo(workspaceName))
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.CREATED.value()).extract().path("data.id");

        // Delete the test workspace
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .when()
                .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + workspaceId)
                .then()
                .assertThat()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void workspaceNameLongerThan128CharactersIsRejected() {
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"" + "x".repeat(129) + "\",\n" +
                        "      \"source\": \"https://github.com/terrakube-io/terraform-azurerm-terrakube-app-registration.git\",\n" +
                        "      \"branch\": \"main\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .assertThat()
                .log()
                .ifValidationFails()
                .body("errors[0].detail", org.hamcrest.Matchers.containsString("128 characters or fewer"))
                .statusCode(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void cannotFlipVariableSensitiveFlag() {
        String varId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"key\": \"secret_flag_key\",\n" +
                        "      \"value\": \"plain_val\",\n" +
                        "      \"sensitive\": false,\n" +
                        "      \"hcl\": false,\n" +
                        "      \"category\": \"ENV\",\n" +
                        "      \"description\": \"secret test\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable")
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");

        // Hardening: flipping sensitive from false to true must succeed
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"id\": \"" + varId + "\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"sensitive\": true\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable/" + varId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());

        // Unmasking: flipping sensitive from true to false must be forbidden
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"id\": \"" + varId + "\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"sensitive\": false\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable/" + varId)
                .then()
                .statusCode(HttpStatus.FORBIDDEN.value());

        // Updating value with sensitive: true (unchanged) must succeed
        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"variable\",\n" +
                        "    \"id\": \"" + varId + "\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"value\": \"new_secret_val\",\n" +
                        "      \"sensitive\": true\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/5ed411ca-7ab8-4d2f-b591-02d0d5788afc/variable/" + varId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    void invalidWorkspaceNamesAreRejectedWithBadRequestOnElideAndTfeApi() {
        for (String invalidName : new String[] {"bad:name", "bad#name", "bad name"}) {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"" + invalidName + "\",\n" +
                            "      \"source\": \"empty\",\n" +
                            "      \"branch\": \"remote-content\",\n" +
                            "      \"terraformVersion\": \"1.0.11\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspaces\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"" + invalidName + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .post("/remote/tfe/v2/organizations/simple/workspaces")
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        }

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspaces\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"" + "x".repeat(129) + "\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/remote/tfe/v2/organizations/simple/workspaces")
                .then()
                .body("errors[0].detail", org.hamcrest.Matchers.containsString("128 characters or fewer"))
                .statusCode(HttpStatus.BAD_REQUEST.value());

        String validId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body("{\n" +
                        "  \"data\": {\n" +
                        "    \"type\": \"workspace\",\n" +
                        "    \"attributes\": {\n" +
                        "      \"name\": \"valid-rename-target\",\n" +
                        "      \"source\": \"empty\",\n" +
                        "      \"branch\": \"remote-content\",\n" +
                        "      \"terraformVersion\": \"1.0.11\"\n" +
                        "    }\n" +
                        "  }\n" +
                        "}")
                .when()
                .post("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace")
                .then()
                .statusCode(HttpStatus.CREATED.value())
                .extract()
                .path("data.id");

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + validId + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"bad:rename\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + validId)
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());
        } finally {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                    .when()
                    .delete("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + validId)
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        }
    }

    @Test
    void legacyWorkspaceNameRemainsEditableForOtherFieldsAndReturnedByTfeCreate() {
        var organization = organizationRepository.findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8"))
                .orElseThrow();
        io.terrakube.api.rs.workspace.Workspace legacy = new io.terrakube.api.rs.workspace.Workspace();
        legacy.setName("legacy.name");
        legacy.setSource("empty");
        legacy.setBranch("remote-content");
        legacy.setTerraformVersion("1.0.11");
        legacy.setOrganization(organization);
        legacy = workspaceRepository.save(legacy);

        try {
            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + legacy.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"description\": \"Updated without changing legacy name\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + legacy.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"bad:x\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch("/api/v1/organization/d9b58bd3-f3fc-4056-a026-1163297e80a8/workspace/" + legacy.getId())
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());

            given()
                    .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspaces\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"legacy.name\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .post("/remote/tfe/v2/organizations/simple/workspaces")
                    .then()
                    .body("data.attributes.name", IsEqual.equalTo("legacy.name"))
                    .statusCode(HttpStatus.CREATED.value());
        } finally {
            workspaceRepository.deleteById(legacy.getId());
        }
    }

    @Autowired
    private VcsRepository vcsRepository;

    @Test
    void sourceOnlyEditCannotRedirectAnAttachedConnection() {
        Organization org = organizationRepository.findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8"))
                .orElseThrow();
        Vcs vcs = new Vcs();
        vcs.setName("source-" + UUID.randomUUID());
        vcs.setDescription("Source validation");
        vcs.setOrganization(org);
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setEndpoint("https://git.example.org:8443");
        vcs.setClientId("test");
        vcs.setClientSecret("test");
        vcs.setCallback(UUID.randomUUID().toString());
        vcs = vcsRepository.save(vcs);
        var workspace = new io.terrakube.api.rs.workspace.Workspace();
        workspace.setName("source-" + UUID.randomUUID());
        workspace.setSource("https://git.example.org:8443/team/original.git");
        workspace.setVcs(vcs);
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.9.0");
        workspace.setOrganization(org);
        workspace = workspaceRepository.save(workspace);
        try {
            String path = "/api/v1/organization/" + org.getId() + "/workspace/" + workspace.getId();
            String token = generatePAT("TERRAKUBE_DEVELOPERS");
            String body = """
                    {"data":{"type":"workspace","id":"%s","attributes":{"source":"%s"}}}
                    """;
            given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                    .body(body.formatted(workspace.getId(), "https://git.example.org/team/new.git"))
                    .patch(path).then().statusCode(400);
            assertEquals(workspace.getSource(),
                    workspaceRepository.findById(workspace.getId()).orElseThrow().getSource());
            given().headers("Authorization", "Bearer " + token, "Content-Type", "application/vnd.api+json")
                    .body(body.formatted(workspace.getId(), "https://git.example.org:8443/team/new.git"))
                    .patch(path).then().statusCode(204);
        } finally {
            workspaceRepository.deleteById(workspace.getId());
            vcsRepository.deleteById(vcs.getId());
        }
    }

    @Test
    void moduleSshKeyMustBelongToWorkspaceOrganization() {
        Organization orgA = organizationRepository.findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8"))
                .orElseThrow();
        Organization orgB = new Organization();
        orgB.setName("other-ssh-org-" + UUID.randomUUID().toString().substring(0, 8));
        orgB.setDescription("Other org for SSH key isolation test");
        orgB = organizationRepository.save(orgB);

        Ssh sshA = new Ssh();
        sshA.setName("org-a-key");
        sshA.setDescription("Org A key");
        sshA.setPrivateKey("org-a-private-key");
        sshA.setSshType(SshType.ed25519);
        sshA.setOrganization(orgA);
        sshA = sshRepository.save(sshA);

        Ssh sshB = new Ssh();
        sshB.setName("org-b-key");
        sshB.setDescription("Org B key");
        sshB.setPrivateKey("org-b-private-key");
        sshB.setSshType(SshType.ed25519);
        sshB.setOrganization(orgB);
        sshB = sshRepository.save(sshB);

        io.terrakube.api.rs.workspace.Workspace ws = new io.terrakube.api.rs.workspace.Workspace();
        ws.setName("ssh-scope-ws-" + UUID.randomUUID().toString().substring(0, 8));
        ws.setSource("empty");
        ws.setBranch("remote-content");
        ws.setTerraformVersion("1.0.11");
        ws.setOrganization(orgA);
        ws = workspaceRepository.save(ws);

        String pat = generatePAT("TERRAKUBE_DEVELOPERS");
        String orgPath = "/api/v1/organization/" + orgA.getId();
        try {
            // CREATE with foreign-org moduleSshKey -> 403
            given()
                    .headers("Authorization", "Bearer " + pat, "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"name\": \"ssh-create-blocked-" + UUID.randomUUID().toString().substring(0, 8) + "\",\n" +
                            "      \"source\": \"empty\",\n" +
                            "      \"branch\": \"remote-content\",\n" +
                            "      \"terraformVersion\": \"1.0.11\",\n" +
                            "      \"moduleSshKey\": \"" + sshB.getId() + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .post(orgPath + "/workspace")
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            // PATCH with foreign-org moduleSshKey -> 403
            given()
                    .headers("Authorization", "Bearer " + pat, "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + ws.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"moduleSshKey\": \"" + sshB.getId() + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch(orgPath + "/workspace/" + ws.getId())
                    .then()
                    .statusCode(HttpStatus.FORBIDDEN.value());

            // PATCH with malformed moduleSshKey -> 400
            given()
                    .headers("Authorization", "Bearer " + pat, "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + ws.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"moduleSshKey\": \"not-a-uuid\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch(orgPath + "/workspace/" + ws.getId())
                    .then()
                    .statusCode(HttpStatus.BAD_REQUEST.value());

            // PATCH with same-org moduleSshKey -> 204
            given()
                    .headers("Authorization", "Bearer " + pat, "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + ws.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"moduleSshKey\": \"" + sshA.getId() + "\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch(orgPath + "/workspace/" + ws.getId())
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());

            // PATCH clearing moduleSshKey with empty string (UI behavior) -> 204
            given()
                    .headers("Authorization", "Bearer " + pat, "Content-Type", "application/vnd.api+json")
                    .body("{\n" +
                            "  \"data\": {\n" +
                            "    \"type\": \"workspace\",\n" +
                            "    \"id\": \"" + ws.getId() + "\",\n" +
                            "    \"attributes\": {\n" +
                            "      \"moduleSshKey\": \"\"\n" +
                            "    }\n" +
                            "  }\n" +
                            "}")
                    .when()
                    .patch(orgPath + "/workspace/" + ws.getId())
                    .then()
                    .statusCode(HttpStatus.NO_CONTENT.value());
        } finally {
            workspaceRepository.deleteById(ws.getId());
            sshRepository.deleteById(sshA.getId());
            sshRepository.deleteById(sshB.getId());
            organizationRepository.deleteById(orgB.getId());
        }
    }

}
