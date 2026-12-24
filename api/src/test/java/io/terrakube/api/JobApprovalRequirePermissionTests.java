package io.terrakube.api;

import graphql.AssertException;
import io.restassured.response.ValidatableResponse;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.Workspace;
import org.apache.calcite.avatica.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

@TestPropertySource(properties = "io.terrakube.approval.require-permission-without-team=true")
class JobApprovalRequirePermissionTests extends ServerApplicationTests {

    private static final String ORGANIZATION_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String DEVELOPERS_TEAM_ID = "58529721-425e-44d7-8b0d-1d515043c2f7";

    Workspace workspace;
    Organization organization;

    @BeforeAll
    public void setupSuite() {
        organization = organizationRepository.getReferenceById(UUID.fromString(ORGANIZATION_ID));
        stubFor(post(urlPathEqualTo("/api/v1/terraform-rs"))
                .willReturn(aResponse().withStatus(HttpStatus.ACCEPTED.value()).withBody("")));
    }

    @BeforeEach
    public void setup() throws Exception {
        MockitoAnnotations.openMocks(this);
        pauseScheduler();
        try {
            doReturn(valueOperations).when(redisTemplate).opsForValue();
            when(valueOperations.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        } finally {
            resumeScheduler();
        }
        wireMockServer.resetAll();

        workspace = new Workspace();
        workspace.setName(UUID.randomUUID().toString());
        workspace.setSource("https://github.com/terrakube-io/terrakube-docker-compose.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.2.5");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);
    }

    @AfterEach
    public void tearDown() {
        developersCanManageJobs(false);
        workspace.setDeleted(true);
        workspaceRepository.save(workspace);
    }

    @Test
    public void approvalWithoutDesignatedTeamIsRefusedToAUserWithoutApprovePermission() {
        String jobId = jobWaitingForApproval();
        developersCanManageJobs(false);

        for (JobStatus decision : new JobStatus[] {JobStatus.approved, JobStatus.rejected}) {
            patchStatus(jobId, decision).statusCode(HttpStatus.FORBIDDEN.value());
        }
        Job refused = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals(JobStatus.waitingApproval, refused.getStatus());
        assertNull(refused.getApprovedBy());
    }

    @Test
    public void approvalWithoutDesignatedTeamIsAllowedToATeamWithApprovePermission() {
        String jobId = jobWaitingForApproval();

        patchStatus(jobId, JobStatus.approved).statusCode(HttpStatus.NO_CONTENT.value());
        Job approved = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals("test@terrakube.io", approved.getApprovedBy());
        assertNotNull(approved.getApprovedAt());
    }

    @Test
    public void approvalWithoutDesignatedTeamIsAllowedToTheInstanceOwner() {
        String jobId = jobWaitingForApproval();
        developersCanManageJobs(false);

        given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_ADMIN"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, JobStatus.approved))
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/job/" + jobId)
                .then()
                .statusCode(HttpStatus.NO_CONTENT.value());
    }

    @Test
    public void approvalWithDesignatedTeamIsAllowedToAUserWithApprovePermissionOutsideThatTeam() {
        String jobId = jobWaitingForApproval("SOME_OTHER_TEAM");

        patchStatus(jobId, JobStatus.approved).statusCode(HttpStatus.NO_CONTENT.value());
        Job approved = jobRepository.findById(Integer.parseInt(jobId)).orElseThrow();
        assertEquals("SOME_OTHER_TEAM", approved.getApprovalTeam());
        assertEquals(JobStatus.approved, approved.getStatus());
    }

    @Test
    public void approvalWithDesignatedTeamIsRefusedToAUserWithoutApprovePermissionOutsideThatTeam() {
        String jobId = jobWaitingForApproval("SOME_OTHER_TEAM");
        developersCanManageJobs(false);

        patchStatus(jobId, JobStatus.approved).statusCode(HttpStatus.FORBIDDEN.value());
        assertEquals(JobStatus.waitingApproval, jobRepository.findById(Integer.parseInt(jobId)).orElseThrow().getStatus());
    }

    private String jobWaitingForApproval() {
        return jobWaitingForApproval(null);
    }

    private String jobWaitingForApproval(String approvalTeam) {
        String teamLine = approvalTeam == null ? "" : "  team: " + approvalTeam + "\n";
        Template template = new Template();
        template.setName("ze-template");
        template.setTcl(Base64.encodeBytes(("flow:\n- name: Approve\n  type: approval\n" + teamLine).getBytes()));
        template.setOrganization(organization);
        template = templateRepository.save(template);

        developersCanManageJobs(true);
        String jobId = given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(jobDefinition(template.getId().toString()))
                .post("/api/v1/organization/" + ORGANIZATION_ID + "/job")
                .then()
                .extract()
                .path("data.id");
        awaitJobStatus(jobId, JobStatus.waitingApproval, Duration.ofSeconds(10));
        return jobId;
    }

    private ValidatableResponse patchStatus(String jobId, JobStatus status) {
        return given()
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Content-Type", "application/vnd.api+json")
                .body(statusChangePayload(jobId, status))
                .patch("/api/v1/organization/" + ORGANIZATION_ID + "/job/" + jobId)
                .then();
    }

    private void developersCanManageJobs(boolean allowed) {
        Team team = teamRepository.findById(UUID.fromString(DEVELOPERS_TEAM_ID)).orElseThrow();
        team.setManageJob(allowed);
        team.setPlanJob(allowed);
        team.setApproveJob(allowed);
        team.setRole("custom");
        teamRepository.save(team);
    }

    private String jobDefinition(String templateReference) {
        return String.format(
                "{\"data\":{\"type\":\"job\",\"attributes\":{\"templateReference\":\"%s\"},"
                        + "\"relationships\":{\"workspace\":{\"data\":{\"type\":\"workspace\",\"id\":\"%s\"}}}}}",
                templateReference, workspace.getId());
    }

    private String statusChangePayload(String jobId, JobStatus status) {
        return String.format(
                "{\"data\": {\"type\": \"job\", \"id\": \"%s\", \"attributes\": {\"status\": \"%s\"}}}",
                jobId, status);
    }

    private void awaitJobStatus(String jobId, JobStatus status, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (jobRepository.findById(Integer.parseInt(jobId)).filter(job -> status.equals(job.getStatus())).isPresent()) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertException(String.format("Timeout waiting for job %s to reach status %s", jobId, status));
    }
}
