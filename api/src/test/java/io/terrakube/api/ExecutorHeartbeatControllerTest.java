package io.terrakube.api;

import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.quartz.SchedulerException;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The heartbeat of an executor that cannot reach Redis, recorded by the API under the executor's own key. */
class ExecutorHeartbeatControllerTest extends ExecutorStorageTestSupport {

    @BeforeEach
    void mockRedis() throws SchedulerException {
        pauseScheduler();
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @AfterEach
    void resume() throws SchedulerException {
        resumeScheduler();
    }

    private String heartbeatPath(String org, String job) {
        return "/executor/v1/organization/" + org + "/job/" + job + "/heartbeat";
    }

    private io.restassured.response.ValidatableResponse beat(String token, String org, String job) {
        return as(token).when().put(heartbeatPath(org, job)).then();
    }

    @Test
    void theHeartbeatIsTheKeyAndLifetimeTheSweepReads() {
        beat(generateExecutorToken(jobId), ORG_ID, String.valueOf(jobId)).statusCode(HttpStatus.NO_CONTENT.value());

        verify(valueOperations).set("executor-job-heartbeat:" + jobId, "1", Duration.ofSeconds(45));
    }

    @Test
    void onlyTheExecutorOfTheRunningJobRecordsIt() {
        beat(null, ORG_ID, String.valueOf(jobId)).statusCode(HttpStatus.UNAUTHORIZED.value());
        int otherJob = newRunningJob(ORG_ID, WORKSPACE_ID).getId();
        for (String token : List.of(runnerToken(), pat(), generateExecutorToken(otherJob), generateExecutorToken())) {
            beat(token, ORG_ID, String.valueOf(jobId)).statusCode(HttpStatus.FORBIDDEN.value());
        }
        beat(generateExecutorToken(jobId), UUID.randomUUID().toString(), String.valueOf(jobId))
                .statusCode(HttpStatus.NOT_FOUND.value());
        beat(generateExecutorToken(jobId), ORG_ID, "abc").statusCode(HttpStatus.BAD_REQUEST.value());
        setStatus(jobId, JobStatus.completed);
        beat(generateExecutorToken(jobId), ORG_ID, String.valueOf(jobId)).statusCode(HttpStatus.FORBIDDEN.value());

        verify(valueOperations, never()).set(eq("executor-job-heartbeat:" + jobId), any(), any(Duration.class));
    }

    @Test
    void aRedisFailureIsRetryable() {
        doThrow(new IllegalStateException("redis down")).when(valueOperations)
                .set(anyString(), any(), any(Duration.class));

        beat(generateExecutorToken(jobId), ORG_ID, String.valueOf(jobId))
                .statusCode(HttpStatus.SERVICE_UNAVAILABLE.value());
    }
}
