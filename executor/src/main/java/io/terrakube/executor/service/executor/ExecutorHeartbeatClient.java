package io.terrakube.executor.service.executor;

import feign.Param;
import feign.RequestLine;

/**
 * Refreshes and deletes the executor's API-backed job heartbeat when Redis is disabled on the executor.
 */
public interface ExecutorHeartbeatClient {

    @RequestLine("POST /logs/{jobId}/heartbeat")
    void refreshExecutorHeartbeat(@Param("jobId") String jobId);

    @RequestLine("DELETE /logs/{jobId}/heartbeat")
    void deleteExecutorHeartbeat(@Param("jobId") String jobId);
}
