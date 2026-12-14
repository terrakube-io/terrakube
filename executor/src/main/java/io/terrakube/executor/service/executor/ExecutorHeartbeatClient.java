package io.terrakube.executor.service.executor;

import feign.Param;
import feign.RequestLine;

/**
 * The job heartbeat through the API, for an executor without Redis ({@code io.executor.heartbeat-via-api}).
 * The API sets the same {@code executor-job-heartbeat:<job>} key, with the same TTL, that
 * {@link JobExecutionWatchdog} sets in Redis otherwise. Built in {@code TerrakubeClientConfiguration} with
 * the interceptor of {@code TerrakubeClient}, so each request carries a service token for its job. It lives
 * here because {@code TerrakubeClient} comes from the terrakube-client library.
 */
public interface ExecutorHeartbeatClient {

    @RequestLine("PUT /executor/v1/organization/{organizationId}/job/{jobId}/heartbeat")
    void heartbeat(@Param("organizationId") String organizationId, @Param("jobId") String jobId);
}
