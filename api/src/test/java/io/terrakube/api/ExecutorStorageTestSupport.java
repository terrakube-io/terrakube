package io.terrakube.api;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.controller.ExecutorPayloads;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * A running job with one step, as the executor sees it, for the endpoints an executor without storage access
 * uses instead of writing to storage itself.
 */
abstract class ExecutorStorageTestSupport extends ServerApplicationTests {

    static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    static final String WORKSPACE_ID = "5ed411ca-7ab8-4d2f-b591-02d0d5788afc";
    static final String SHA_HEADER = ExecutorPayloads.SHA256_HEADER;

    @Autowired
    StorageTypeService storageTypeService;

    @Autowired
    ExecutorPayloads executorPayloads;

    int jobId;
    String stepId;

    @BeforeEach
    void createJobAndStep() {
        jobId = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        stepId = newStep(jobId).getId().toString();
    }

    @AfterEach
    void removeJob() {
        ReflectionTestUtils.setField(executorPayloads, "maxSizeBytes", 104857600L);
        jobRepository.findById(jobId).ifPresent(job -> {
            job.setDeleted(true);
            jobRepository.save(job);
        });
    }

    Step newStep(int forJob) {
        Step step = new Step();
        step.setJob(jobRepository.findById(forJob).orElseThrow());
        step.setStepNumber(100);
        step.setStatus(JobStatus.running);
        return stepRepository.saveAndFlush(step);
    }

    void setStatus(int forJob, JobStatus status) {
        Job job = jobRepository.findById(forJob).orElseThrow();
        job.setStatus(status);
        jobRepository.saveAndFlush(job);
    }

    /** What the executor sends: the service token of the job and the step. */
    String executorToken() {
        return generateExecutorToken(jobId, stepId);
    }

    /** The runner token of the step: what the code the step runs holds. */
    String runnerToken() {
        return generateSystemToken(Map.of("organizationId", ORG_ID, "workspaceId", WORKSPACE_ID,
                "jobId", String.valueOf(jobId), "stepId", stepId));
    }

    String pat() {
        return generatePAT("TERRAKUBE_ADMIN");
    }

    static String sha256(byte[] body) {
        return ExecutorPayloads.sha256(body);
    }

    RequestSpecification as(String token) {
        RequestSpecification request = given();
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    ValidatableResponse put(String token, String path, byte[] body) {
        return put(token, path, body, sha256(body));
    }

    ValidatableResponse put(String token, String path, byte[] body, String sha) {
        RequestSpecification request = as(token).contentType("application/octet-stream").body(body);
        if (sha != null) {
            request = request.header(SHA_HEADER, sha);
        }
        return request.when().put(path).then();
    }

    ValidatableResponse get(String token, String path) {
        return as(token).when().get(path).then();
    }

    ValidatableResponse delete(String token, String path) {
        return as(token).when().delete(path).then();
    }

    void limitUploadsTo(long bytes) {
        ReflectionTestUtils.setField(executorPayloads, "maxSizeBytes", bytes);
    }
}
