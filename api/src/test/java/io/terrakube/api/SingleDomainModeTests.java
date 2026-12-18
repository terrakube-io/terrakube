package io.terrakube.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.plugin.state.RemoteTfeService;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.token.dynamic.OpenIdConfigurationController;
import io.terrakube.api.plugin.vcs.provider.github.GitHubWebhookService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.ContentRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.access.Access;
import io.terrakube.api.rs.workspace.content.Content;

/**
 * Single-domain mode: TerrakubePublicUrl set, TerrakubeHostname unset. Discovery advertises every
 * service under /api on the shared host and generated URLs carry the canonical prefix.
 */
@TestPropertySource(properties = {
    "io.terrakube.public-url=https://app.example.com",
    "io.terrakube.hostname=",
    "spring.quartz.auto-startup=false"
})
class SingleDomainModeTests extends ServerApplicationTests {

    @MockitoBean
    ScheduleJobService scheduleJobService;

    @MockitoBean
    StorageTypeService storageTypeService;

    @Autowired
    ContentRepository contentRepository;

    @Autowired
    AccessRepository accessRepository;

    @Autowired
    GitHubWebhookService gitHubWebhookService;

    @Autowired
    GitLabTokenService gitLabTokenService;

    @Autowired
    RemoteTfeService remoteTfeService;

    @Autowired
    OpenIdConfigurationController openIdConfigurationController;

    @Test
    void discoveryAdvertisesEveryServiceUnderApi() {
        given().when().get("/.well-known/terraform.json").then().statusCode(200)
                .body("size()", equalTo(6))
                .body("'state.v2'", equalTo("/api/remote/state/v2/"))
                .body("'tfe.v2'", equalTo("/api/remote/tfe/v2/"))
                .body("'tfe.v2.1'", equalTo("/api/remote/tfe/v2/"))
                .body("'modules.v1'", equalTo("/api/private-registry/terraform/modules/v1/"))
                .body("'providers.v1'", equalTo("/api/private-registry/terraform/providers/v1/"))
                .body("'login.v1'.client", equalTo("example-app"))
                .body("'login.v1'.ports", contains(10000, 10001));
    }

    @Test
    void discoveryIsAlsoServedUnderCanonicalAlias() {
        given().when().get("/api/.well-known/terraform.json").then().statusCode(200)
                .body("'tfe.v2'", equalTo("/api/remote/tfe/v2/"));
    }

    @Test
    void generatedUrlsUseThePublicApiBase() {
        assertEquals("https://app.example.com/api", ReflectionTestUtils.getField(gitHubWebhookService, "webhookBaseUrl"));
        assertEquals("https://app.example.com/api", ReflectionTestUtils.getField(gitLabTokenService, "oauthBaseUrl"));
        assertEquals("https://app.example.com/api", ReflectionTestUtils.getField(remoteTfeService, "apiBaseUrl"));
        assertEquals("/api", ReflectionTestUtils.getField(remoteTfeService, "apiPathPrefix"));
    }

    @Test
    void cliRunSourceUsesTheCanonicalDownloadRoute() {
        Workspace workspace = new Workspace();
        workspace.setName("single-domain-cli");
        workspace.setOrganization(organizationRepository.getOrganizationByName("simple"));
        workspace.setBranch("remote-content");
        workspace.setSource("empty");
        workspace.setTerraformVersion("1.14.0");
        workspace = workspaceRepository.save(workspace);

        Access grant = new Access();
        grant.setWorkspace(workspace);
        grant.setName("SINGLE_DOMAIN_CLI_PLANNERS");
        grant.setRole("plan");
        grant = accessRepository.save(grant);

        Content configuration = new Content();
        configuration.setWorkspace(workspace);
        configuration.setSpeculative(true);
        configuration.setStatus("uploaded");
        configuration = contentRepository.save(configuration);
        String configurationId = configuration.getId().toString();
        byte[] archive = {1, 2, 3};
        when(storageTypeService.getContentFile(configurationId)).thenReturn(archive);

        Integer jobId = null;
        try {
            jobId = createCliRun(generatePAT(grant.getName()), workspace.getId().toString(), configurationId);
            Job job = jobRepository.findById(jobId).orElseThrow();
            URI source = URI.create(job.getOverrideSource());
            assertEquals("https://app.example.com/api/remote/tfe/v2/configuration-versions/"
                    + configurationId + "/terraformContent.tar.gz", source.toString());

            job.setStatus(JobStatus.running);
            jobRepository.save(job);
            Step step = new Step();
            step.setJob(job);
            step.setName("terraformPlan");
            step.setStatus(JobStatus.running);
            step = stepRepository.save(step);

            String runnerToken = generateSystemToken(Map.of(
                    "organizationId", workspace.getOrganization().getId().toString(),
                    "workspaceId", workspace.getId().toString(),
                    "jobId", jobId.toString(),
                    "stepId", step.getId().toString()));
            byte[] downloaded = given().auth().oauth2(runnerToken)
                    .get(source.getRawPath()).then().statusCode(200).extract().asByteArray();
            assertArrayEquals(archive, downloaded);
        } finally {
            if (jobId != null) {
                stepRepository.deleteAll(stepRepository.findByJobId(jobId));
                jobRepository.deleteById(jobId);
            }
            contentRepository.delete(configuration);
            accessRepository.delete(grant);
            workspaceRepository.delete(workspace);
        }
    }

    private int createCliRun(String token, String workspaceId, String configurationId) {
        Map<String, Object> body = Map.of("data", Map.of(
                "type", "runs",
                "attributes", Map.of("is-destroy", false, "auto-apply", false),
                "relationships", Map.of(
                        "workspace", Map.of("data", Map.of("type", "workspaces", "id", workspaceId)),
                        "configuration-version", Map.of("data", Map.of("type", "configuration-versions", "id", configurationId)))));
        String runId = given().auth().oauth2(token)
                .contentType("application/vnd.api+json").body(body).post("/api/remote/tfe/v2/runs")
                .then().statusCode(201).extract().path("data.id");
        return Integer.parseInt(runId.substring("run-".length()));
    }

    @Test
    void dynamicCredentialIssuerFallsBackToPublicHost() {
        ReflectionTestUtils.setField(openIdConfigurationController, "openIdConfiguration", null);
        given().when().get("/.well-known/openid-configuration").then().statusCode(200)
                .body("issuer", equalTo("https://app.example.com"))
                .body("jwks_uri", equalTo("https://app.example.com/.well-known/jwks"));
    }
}
