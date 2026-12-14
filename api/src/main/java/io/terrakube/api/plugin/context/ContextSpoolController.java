package io.terrakube.api.plugin.context;

import io.terrakube.api.plugin.security.job.ExecutorRequestAccess;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.controller.ExecutorPayloads;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * A context patch the executor could not deliver, spooled through the API by an executor without storage access.
 * It lands where the API's spool recovery reads it ({@link StorageTypeService#getSpooledContextPatch}), in the
 * organization of the job. Executor service token of the job, while it executes.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/context/v1")
public class ContextSpoolController {

    private static final Pattern PHASE = Pattern.compile("^[a-z]{1,32}$");

    private final ExecutorRequestAccess executorRequestAccess;
    private final ExecutorPayloads executorPayloads;
    private final StorageTypeService storageTypeService;

    @PutMapping("/{jobId}/step/{stepId}/spool/{phase}")
    public ResponseEntity<Object> spool(Authentication authentication, HttpServletRequest request,
                                        @PathVariable String jobId, @PathVariable String stepId,
                                        @PathVariable String phase) throws IOException {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.JOB_WRITE, null, null, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        if (!PHASE.matcher(phase).matches()) {
            return ResponseEntity.badRequest().build();
        }
        ExecutorPayloads.Payload payload = executorPayloads.read(request);
        if (!payload.accepted()) {
            return payload.refusal();
        }
        storageTypeService.saveSpooledContextPatch(access.organizationId(), jobId, stepId, phase, payload.body());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }
}
