package io.terrakube.api.plugin.logs;

import io.terrakube.api.plugin.security.job.JobLogAccessService;
import io.terrakube.api.plugin.state.model.logs.Log;
import io.terrakube.api.plugin.state.model.logs.LogsRequest;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.HashSet;
import java.util.Set;

@AllArgsConstructor
@RestController
@Slf4j
@RequestMapping("/logs")
public class LogsController {
    private static final String NOT_THE_EXECUTOR_OF_THE_JOB =
            "Only the executor service token of a job is authorized to write its logs";

    private final LogsService logsService;
    private final LogsProperties properties;
    private final JobLogAccessService jobLogAccessService;

    @PostMapping(produces = "application/vnd.api+json", value = "/{jobId}/setup-consumer-groups")
    public ResponseEntity<Void> setupConsumerGroups(@PathVariable("jobId") String jobId, Principal principal) {
        if (!jobLogAccessService.canWriteLogs(principal instanceof Authentication auth ? auth : null, jobId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_THE_EXECUTOR_OF_THE_JOB);
        }
        log.info("Setting up consumer groups for job {}", jobId);
        logsService.setupConsumerGroups(jobId);
        return ResponseEntity.ok().build();
    }

    @PostMapping(produces = "application/vnd.api+json", value = "")
    public ResponseEntity<Void> appendLogs(@RequestBody LogsRequest logsRequest, Principal principal) {
        Authentication authentication = principal instanceof Authentication auth ? auth : null;
        if (logsRequest == null || logsRequest.getData() == null || logsRequest.getData().isEmpty()) {
            if (!jobLogAccessService.isExecutorDaemon(authentication)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_THE_EXECUTOR_OF_THE_JOB);
            }
            return ResponseEntity.ok().build();
        }
        // The token names one job, so every line of the request has to belong to it. A line without a job
        // is refused with the rest.
        Set<Integer> jobIds = new HashSet<>();
        for (Log line : logsRequest.getData()) {
            jobIds.add(line == null ? null : line.getJobId());
        }
        for (Integer jobId : jobIds) {
            if (jobId == null || !jobLogAccessService.canWriteLogs(authentication, jobId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_THE_EXECUTOR_OF_THE_JOB);
            }
        }

        // Every line counts its text and a fixed overhead, so a request of thousands of empty lines
        // cannot slip under the limit and turn into that many Redis writes.
        long bytes = logsRequest.getData().stream()
                .mapToLong(line -> LogLine.LINE_OVERHEAD_BYTES + LogLine.bytesOf(line.getOutput()))
                .sum();
        if (properties.getAppendMaxBytes() > 0 && bytes > properties.getAppendMaxBytes()) {
            log.warn("Refusing a log request of {} bytes, the limit is {}", bytes, properties.getAppendMaxBytes());
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The log request is larger than " + properties.getAppendMaxBytes() + " bytes");
        }
        log.debug("Appending logs in Redis for job {}", logsRequest.getData().get(0).getJobId());
        logsService.appendLogs(logsRequest.getData());
        for (Integer jobId : jobIds) {
            logsService.refreshExecutorHeartbeat(jobId);
        }
        return ResponseEntity.ok().build();
    }

    @PostMapping(produces = "application/vnd.api+json", value = "/{jobId}/heartbeat")
    public ResponseEntity<Void> refreshHeartbeat(@PathVariable("jobId") String jobId, Principal principal) {
        Authentication authentication = principal instanceof Authentication auth ? auth : null;
        if (!jobLogAccessService.canWriteLogs(authentication, jobId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_THE_EXECUTOR_OF_THE_JOB);
        }
        logsService.refreshExecutorHeartbeat(parseJobId(jobId));
        return ResponseEntity.ok().build();
    }

    @DeleteMapping(produces = "application/vnd.api+json", value = "/{jobId}/heartbeat")
    public ResponseEntity<Void> deleteHeartbeat(@PathVariable("jobId") String jobId, Principal principal) {
        Authentication authentication = principal instanceof Authentication auth ? auth : null;
        if (!jobLogAccessService.canWriteLogs(authentication, jobId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_THE_EXECUTOR_OF_THE_JOB);
        }
        logsService.deleteExecutorHeartbeat(parseJobId(jobId));
        return ResponseEntity.ok().build();
    }

    private static int parseJobId(String jobId) {
        try {
            return Integer.parseInt(jobId.trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid jobId");
        }
    }
}
