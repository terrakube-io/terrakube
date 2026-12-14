package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.security.job.ExecutorRequestAccess;
import io.terrakube.api.plugin.storage.StorageTypeService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * Step output sent by an executor that has no storage access of its own: the final output of a step and the
 * parts archived while it runs. Executor service token of that step only ({@link ExecutorRequestAccess}).
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/tfoutput/v1")
public class ExecutorOutputController {

    static final int MAX_PART_NUMBER = 999_999;

    private final ExecutorRequestAccess executorRequestAccess;
    private final ExecutorPayloads executorPayloads;
    private final StorageTypeService storageTypeService;

    @PutMapping("/organization/{organizationId}/job/{jobId}/step/{stepId}")
    public ResponseEntity<Object> uploadStepOutput(Authentication authentication, HttpServletRequest request,
                                                   @PathVariable String organizationId, @PathVariable String jobId,
                                                   @PathVariable String stepId) throws IOException {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.STEP_WRITE, organizationId, null, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        ExecutorPayloads.Payload payload = executorPayloads.read(request);
        if (!payload.accepted()) {
            return payload.refusal();
        }
        storageTypeService.uploadStepOutput(organizationId, jobId, stepId, payload.body());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @PutMapping("/organization/{organizationId}/job/{jobId}/step/{stepId}/parts/{partNumber}")
    public ResponseEntity<Object> uploadStepOutputPart(Authentication authentication, HttpServletRequest request,
                                                       @PathVariable String organizationId, @PathVariable String jobId,
                                                       @PathVariable String stepId, @PathVariable String partNumber)
            throws IOException {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.STEP_WRITE, organizationId, null, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        int part = parsePartNumber(partNumber);
        if (part < 0) {
            return ResponseEntity.badRequest().build();
        }
        ExecutorPayloads.Payload payload = executorPayloads.read(request);
        if (!payload.accepted()) {
            return payload.refusal();
        }
        storageTypeService.uploadStepOutputPart(organizationId, jobId, stepId, part, payload.body());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @DeleteMapping("/organization/{organizationId}/job/{jobId}/step/{stepId}/parts")
    public ResponseEntity<Object> deleteStepOutputParts(Authentication authentication, @PathVariable String organizationId,
                                                        @PathVariable String jobId, @PathVariable String stepId) {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.STEP_WRITE, organizationId, null, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        storageTypeService.deleteStepOutputParts(organizationId, jobId, stepId);
        return ResponseEntity.noContent().build();
    }

    // 1..999999 (six digits, the width of a part name), -1 for anything else.
    static int parsePartNumber(String value) {
        if (value == null || !value.matches("^[0-9]{1,6}$")) {
            return -1;
        }
        int part = Integer.parseInt(value);
        return part >= 1 && part <= MAX_PART_NUMBER ? part : -1;
    }
}
