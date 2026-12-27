package io.terrakube.api.plugin.binary;

import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.util.Map;
import java.util.Optional;

/**
 * Internal binary cache gateway endpoints for Zero-Secret Executors authenticated via
 * {@code EXECUTOR_SERVICE} JWTs. Never accepts binary uploads from executors.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/internal/binaries")
public class BinaryCacheController {

    private final BinaryCacheService binaryCacheService;
    private final StorageTypeService storageTypeService;
    private final ExecutorServiceScope executorServiceScope;

    @GetMapping(value = "/{tool}/{version}/{os}/{arch}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<BinaryCacheService.BinaryCacheStatus> ensureBinary(
            @PathVariable String tool,
            @PathVariable String version,
            @PathVariable String os,
            @PathVariable String arch,
            @RequestParam(name = "forceStreaming", defaultValue = "false") boolean forceStreaming,
            Authentication authentication) {
        Job boundJob = requireBoundJob(authentication);
        try {
            BinaryCacheService.BinaryCacheStatus status = binaryCacheService.ensureBinary(
                    boundJob.getId(), tool, version, os, arch, forceStreaming);
            if ("DOWNLOADING".equals(status.status())) {
                ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.ACCEPTED)
                        .cacheControl(CacheControl.noStore());
                if (status.retryAfterSeconds() != null) {
                    builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(status.retryAfterSeconds()));
                }
                return builder.body(status);
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(status);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (BinaryCacheRateLimitException e) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, e.getMessage(), e);
        }
    }

    @GetMapping(value = "/{tool}/{version}/{os}/{arch}/content", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> streamBinaryContent(
            @PathVariable String tool,
            @PathVariable String version,
            @PathVariable String os,
            @PathVariable String arch,
            Authentication authentication) {
        requireBoundJob(authentication);
        BinaryCacheService.Coordinates coords;
        try {
            coords = binaryCacheService.validateAndNormalizeCoordinates(tool, version, os, arch);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        if (binaryCacheService.trusted(coords).isEmpty()) return ResponseEntity.notFound().build();
        Optional<InputStream> streamOpt = storageTypeService.openCachedBinaryStream(
                coords.tool(), coords.version(), coords.os(), coords.arch());
        if (streamOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        InputStream stream = streamOpt.get();
        StreamingResponseBody body = outputStream -> {
            try (stream) {
                stream.transferTo(outputStream);
            }
        };
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(body);
    }

    private Job requireBoundJob(Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Executor service token required");
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        if (!ExecutorServiceScope.isExecutorService(claims)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token is not an EXECUTOR_SERVICE token");
        }
        Job boundJob = executorServiceScope.boundJob(claims)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Token is not bound to a valid job"));
        JobStatus status = boundJob.getStatus();
        if (status == null || !ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT.contains(status)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Bound job " + boundJob.getId() + " is not in an active execution status (" + status + ")");
        }
        return boundJob;
    }
}
