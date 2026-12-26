package io.terrakube.api.plugin.logs;

import io.terrakube.api.plugin.security.job.JobLogAccessService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.plugin.state.model.logs.Log;
import io.terrakube.api.plugin.state.model.logs.LogsRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LogsControllerTest {

    private final LogsService logsService = mock(LogsService.class);
    private final LogsProperties properties = new LogsProperties();
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final JobLogAccessService jobLogAccessService = new JobLogAccessService(jobRepository, null, null, null,
            null, new ExecutorServiceScope(jobRepository), "");
    private final LogsController controller = new LogsController(logsService, properties, jobLogAccessService);

    @BeforeEach
    void theJobsExist() {
        when(jobRepository.findById(42)).thenReturn(Optional.of(job(42)));
        when(jobRepository.findById(43)).thenReturn(Optional.of(job(43)));
    }

    private static Job job(int id) {
        Job job = new Job();
        job.setId(id);
        return job;
    }

    // What the executor daemon sends: a token for the job the lines belong to.
    private static JwtAuthenticationToken executorServiceToken() {
        return executorServiceToken(42);
    }

    private static JwtAuthenticationToken executorServiceToken(Integer jobId) {
        Jwt.Builder jwt = Jwt.withTokenValue("mock-executor-token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("sub", "TerrakubeInternal (EXECUTOR)")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        if (jobId != null) {
            jwt.claim("jobId", String.valueOf(jobId));
        }
        return new JwtAuthenticationToken(jwt.build());
    }

    private static JwtAuthenticationToken workspaceExecutorToken(int jobId) {
        Jwt jwt = Jwt.withTokenValue("mock-runner-token")
                .header("alg", "none")
                .claim("iss", "TerrakubeInternal")
                .claim("workspaceId", UUID.randomUUID().toString())
                .claim("jobId", String.valueOf(jobId))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    private static JwtAuthenticationToken userPatToken() {
        Jwt jwt = Jwt.withTokenValue("mock-pat-token")
                .header("alg", "none")
                .claim("iss", "https://auth.terrakube.io")
                .claim("email", "attacker@corp.com")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    private LogsRequest request(String... outputs) {
        LogsRequest request = new LogsRequest();
        request.setData(java.util.Arrays.stream(outputs).map(output -> {
            Log log = new Log();
            log.setJobId(42);
            log.setStepId("1");
            log.setLineNumber(1);
            log.setOutput(output);
            return log;
        }).toList());
        return request;
    }

    // A line counts its text plus a fixed overhead.
    private static long cost(int lines, int textBytes) {
        return (long) lines * LogLine.LINE_OVERHEAD_BYTES + textBytes;
    }

    @Test
    void aRequestExactlyAtTheLimitIsAppended() {
        properties.setAppendMaxBytes(cost(2, 100));

        controller.appendLogs(request("a".repeat(50), "b".repeat(50)), executorServiceToken());

        verify(logsService).appendLogs(any());
    }

    @Test
    void aRequestOneByteOverTheLimitIsRefusedWith413AndNothingIsWritten() {
        properties.setAppendMaxBytes(cost(2, 100));

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("a".repeat(50), "b".repeat(51)), executorServiceToken()));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void theLimitCountsBytesNotCharacters() {
        properties.setAppendMaxBytes(cost(1, 100));

        // 60 characters of two bytes each are 120 bytes.
        assertThrows(ResponseStatusException.class, () -> controller.appendLogs(request("é".repeat(60)), executorServiceToken()));
    }

    @Test
    void manyEmptyLinesAreStillRefused() {
        properties.setAppendMaxBytes(cost(10, 0));

        String[] empty = new String[11];
        java.util.Arrays.fill(empty, "");

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request(empty), executorServiceToken()));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void aLimitOfZeroTurnsTheCheckOff() {
        properties.setAppendMaxBytes(0);

        controller.appendLogs(request("a".repeat(10_000_000)), executorServiceToken());

        verify(logsService).appendLogs(any());
    }

    @Test
    void anEmptyRequestIsAcceptedAndWritesNothing() {
        assertEquals(HttpStatus.OK, controller.appendLogs(request(), executorServiceToken()).getStatusCode());

        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void aRequestWithoutDataIsAcceptedInsteadOfFailingWithAnError() {
        // The body {} has no data list.
        assertEquals(HttpStatus.OK, controller.appendLogs(new LogsRequest(), executorServiceToken()).getStatusCode());
        assertEquals(HttpStatus.OK, controller.appendLogs(null, executorServiceToken()).getStatusCode());

        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void appendLogsWithUserPatTokenIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("injected log line"), userPatToken()));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void appendLogsWithNullPrincipalIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("injected log line"), null));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void appendLogsWithWorkspaceExecutorTokenIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("executor line"), workspaceExecutorToken(42)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void setupConsumerGroupsWithExecutorTokenSucceeds() {
        assertEquals(HttpStatus.OK, controller.setupConsumerGroups("42", executorServiceToken()).getStatusCode());
        verify(logsService).setupConsumerGroups("42");
    }

    // --- GHSA-jh8m-j8wq-fx4j: the executor service token writes the logs of its own job only ----------

    @Test
    void appendLogsWithTheTokenOfAnotherJobIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("a line of job 42"), executorServiceToken(43)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void appendLogsThatMixesInALineOfAnotherJobIsForbiddenAsAWhole() {
        LogsRequest mixed = request("mine", "theirs");
        mixed.getData().get(1).setJobId(43);

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(mixed, executorServiceToken(42)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void appendLogsWithALineThatNamesNoJobIsForbidden() {
        LogsRequest request = request("no job");
        request.getData().get(0).setJobId(null);

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request, executorServiceToken(42)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).appendLogs(any());
    }

    @Test
    void anExecutorServiceTokenThatNamesNoJobWritesNoLogs() {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request("a line"), executorServiceToken(null))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.appendLogs(request(), executorServiceToken(null))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.setupConsumerGroups("42", executorServiceToken(null))).getStatusCode());

        verify(logsService, never()).appendLogs(any());
        verify(logsService, never()).setupConsumerGroups(any());
    }

    @Test
    void setupConsumerGroupsWithTheTokenOfAnotherJobIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.setupConsumerGroups("42", executorServiceToken(43)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).setupConsumerGroups("42");
    }

    @Test
    void setupConsumerGroupsWithUserPatTokenIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.setupConsumerGroups("42", userPatToken()));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).setupConsumerGroups("42");
    }

    @Test
    void setupConsumerGroupsWithWorkspaceExecutorTokenIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.setupConsumerGroups("42", workspaceExecutorToken(42)));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).setupConsumerGroups("42");
    }

    @Test
    void setupConsumerGroupsWithNullPrincipalIsForbidden() {
        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.setupConsumerGroups("42", null));

        assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
        verify(logsService, never()).setupConsumerGroups("42");
    }

    @Test
    void appendLogsRefreshesExecutorHeartbeatForWrittenJobs() {
        controller.appendLogs(request("hello"), executorServiceToken(42));

        verify(logsService).appendLogs(any());
        verify(logsService).refreshExecutorHeartbeat(42);
    }

    @Test
    void heartbeatEndpointsAllowActiveExecutorAndRejectOthers() {
        assertEquals(HttpStatus.OK, controller.refreshHeartbeat("42", executorServiceToken(42)).getStatusCode());
        verify(logsService).refreshExecutorHeartbeat(42);

        assertEquals(HttpStatus.OK, controller.deleteHeartbeat("42", executorServiceToken(42)).getStatusCode());
        verify(logsService).deleteExecutorHeartbeat(42);

        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.refreshHeartbeat("42", executorServiceToken(43))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.refreshHeartbeat("42", workspaceExecutorToken(42))).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.deleteHeartbeat("42", userPatToken())).getStatusCode());
    }
}
