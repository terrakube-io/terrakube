package io.terrakube.api;

import io.restassured.config.DecoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * The two JSON types compress over real HTTP; step logs stay uncompressed so HEAD keeps its
 * Content-Length for the UI's tail Range request. See docs/ops/api-response-compression.md.
 */
class ResponseCompressionTests extends ServerApplicationTests {

    private static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String WORKSPACE_ID = "5ed411ca-7ab8-4d2f-b591-02d0d5788afc";
    private static final String WORKSPACE_PATH = "/api/v1/organization/" + ORG_ID + "/workspace/" + WORKSPACE_ID;
    private static final String CONTEXT_FILE = "%s/.terraform-spring-boot/local/output/context/%s/context.json";
    private static final String OUTPUT_FILE = "%s/.terraform-spring-boot/local/output/%s/%s/%s.tfoutput";
    private static final int TAIL_BYTES = 262144;

    @Value("${io.terrakube.ui.url}")
    private String uiUrl;

    @BeforeEach
    public void setup() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    private static RestAssuredConfig noDecoding() {
        return RestAssuredConfig.config().decoderConfig(DecoderConfig.decoderConfig().noContentDecoders());
    }

    private Job newCompletedJob() {
        Organization org = organizationRepository.findById(UUID.fromString(ORG_ID)).orElseThrow();
        Workspace ws = workspaceRepository.findById(UUID.fromString(WORKSPACE_ID)).orElseThrow();
        Job job = new Job();
        job.setOrganization(org);
        job.setWorkspace(ws);
        job.setStatus(JobStatus.completed);
        return jobRepository.save(job);
    }

    @Test
    void compressesALargeJsonApiResponseWhenTheClientAcceptsGzip() {
        given()
                .config(noDecoding())
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"), "Origin", uiUrl)
                .header("Accept-Encoding", "gzip")
                .queryParam("include", "job,variable,history,schedule,vcs,agent,organization,webhook,reference,project")
                .when()
                .get(WORKSPACE_PATH)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    void compressesALargeJsonContextResponseWhenTheClientAcceptsGzip() throws IOException {
        Job job = newCompletedJob();
        StringBuilder context = new StringBuilder("{\"terrakubeUI\":{\"items\":[");
        for (int i = 0; i < 200; i++) {
            context.append(i == 0 ? "" : ",").append("{\"name\":\"resource_").append(i).append("\",\"type\":\"null_resource\"}");
        }
        context.append("]}}");
        FileUtils.writeStringToFile(
                new File(String.format(CONTEXT_FILE, FileUtils.getUserDirectoryPath(), job.getId())),
                context.toString(), StandardCharsets.UTF_8);

        given()
                .config(noDecoding())
                .headers("Authorization", "Bearer " + generatePAT("TERRAKUBE_DEVELOPERS"))
                .header("Accept-Encoding", "gzip")
                .when()
                .get("/context/v1/" + job.getId())
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .header("Content-Encoding", equalTo("gzip"));
    }

    @Test
    void largeStepLogKeepsContentLengthOnHeadAndServesATailRange() throws IOException {
        Job job = newCompletedJob();
        Step step = new Step();
        step.setJob(job);
        step.setStepNumber(100);
        step.setStatus(JobStatus.completed);
        step = stepRepository.save(step);

        int size = 3 * 1024 * 1024;
        byte[] log = new byte[size];
        for (int i = 0; i < size; i++) {
            log[i] = (byte) ('a' + (i % 26));
        }
        FileUtils.writeByteArrayToFile(
                new File(String.format(OUTPUT_FILE, FileUtils.getUserDirectoryPath(), ORG_ID, job.getId(), step.getId())),
                log);
        String path = "/tfoutput/v1/organization/" + ORG_ID + "/job/" + job.getId() + "/step/" + step.getId();
        String token = generatePAT("TERRAKUBE_DEVELOPERS");

        given()
                .config(noDecoding())
                .headers("Authorization", "Bearer " + token)
                .header("Accept-Encoding", "gzip")
                .when()
                .head(path)
                .then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.OK.value())
                .header("Content-Length", equalTo(String.valueOf(size)))
                .header("Content-Encoding", nullValue());

        Response tail = given()
                .config(noDecoding())
                .headers("Authorization", "Bearer " + token)
                .header("Accept-Encoding", "gzip")
                .header("Range", "bytes=-" + TAIL_BYTES)
                .when()
                .get(path);
        tail.then()
                .log()
                .ifValidationFails()
                .statusCode(HttpStatus.PARTIAL_CONTENT.value())
                .header("Content-Range", equalTo("bytes " + (size - TAIL_BYTES) + "-" + (size - 1) + "/" + size))
                .header("Content-Encoding", nullValue());
        assertEquals(TAIL_BYTES, tail.asByteArray().length);
    }
}
