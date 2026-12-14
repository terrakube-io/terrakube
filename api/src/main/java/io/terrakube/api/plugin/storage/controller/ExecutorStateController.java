package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.security.job.ExecutorRequestAccess;
import io.terrakube.api.plugin.storage.StorageTypeService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Plan files, state history and plan artifacts sent and read by an executor that has no storage access of its
 * own. Live state is not here: it goes through the HTTP backend ({@code /backend/terraform.tfstate}).
 *
 * <p>Writes take the executor service token of the job while the job executes; reads take one whose job runs
 * in the same workspace, since a policy drift evaluation reads the plan of another job ({@link ExecutorRequestAccess}).
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/tfstate/v1/organization/{organizationId}/workspace/{workspaceId}/job/{jobId}")
public class ExecutorStateController {

    private final ExecutorRequestAccess executorRequestAccess;
    private final ExecutorPayloads executorPayloads;
    private final StorageTypeService storageTypeService;

    private interface Store {
        void save(byte[] body);
    }

    @PutMapping("/step/{stepId}/plan")
    public ResponseEntity<Object> uploadPlan(Authentication authentication, HttpServletRequest request,
                                             @PathVariable String organizationId, @PathVariable String workspaceId,
                                             @PathVariable String jobId, @PathVariable String stepId) throws IOException {
        return upload(authentication, request, organizationId, workspaceId, jobId, stepId,
                body -> storageTypeService.uploadTerraformPlan(organizationId, workspaceId, jobId, stepId, body));
    }

    @GetMapping("/step/{stepId}/plan")
    public ResponseEntity<byte[]> getPlan(Authentication authentication, @PathVariable String organizationId,
                                          @PathVariable String workspaceId, @PathVariable String jobId,
                                          @PathVariable String stepId) {
        ExecutorRequestAccess.Result access = read(authentication, organizationId, workspaceId, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        return ExecutorPayloads.serve(storageTypeService.getTerraformPlan(organizationId, workspaceId, jobId, stepId));
    }

    @PutMapping("/step/{stepId}/plan.json")
    public ResponseEntity<Object> uploadPlanJson(Authentication authentication, HttpServletRequest request,
                                                 @PathVariable String organizationId, @PathVariable String workspaceId,
                                                 @PathVariable String jobId, @PathVariable String stepId) throws IOException {
        return upload(authentication, request, organizationId, workspaceId, jobId, stepId,
                body -> storageTypeService.uploadTerraformPlanJson(organizationId, workspaceId, jobId, stepId, body));
    }

    @GetMapping("/step/{stepId}/plan.json")
    public ResponseEntity<byte[]> getPlanJson(Authentication authentication, @PathVariable String organizationId,
                                              @PathVariable String workspaceId, @PathVariable String jobId,
                                              @PathVariable String stepId) {
        ExecutorRequestAccess.Result access = read(authentication, organizationId, workspaceId, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        return ExecutorPayloads.serve(storageTypeService.getTerraformPlanJson(organizationId, workspaceId, jobId, stepId));
    }

    @PutMapping("/history/{historyId}/state.json")
    public ResponseEntity<Object> uploadHistoryJson(Authentication authentication, HttpServletRequest request,
                                                    @PathVariable String organizationId, @PathVariable String workspaceId,
                                                    @PathVariable String jobId, @PathVariable String historyId) throws IOException {
        if (!ExecutorRequestAccess.isUuid(historyId)) {
            return badSegmentOrDenied(authentication, organizationId, workspaceId, jobId);
        }
        return upload(authentication, request, organizationId, workspaceId, jobId, null,
                body -> storageTypeService.uploadTerraformStateJson(organizationId, workspaceId,
                        new String(body, StandardCharsets.UTF_8), historyId));
    }

    @PutMapping("/history/{historyId}/state.raw.json")
    public ResponseEntity<Object> uploadHistoryRaw(Authentication authentication, HttpServletRequest request,
                                                   @PathVariable String organizationId, @PathVariable String workspaceId,
                                                   @PathVariable String jobId, @PathVariable String historyId) throws IOException {
        if (!ExecutorRequestAccess.isUuid(historyId)) {
            return badSegmentOrDenied(authentication, organizationId, workspaceId, jobId);
        }
        return upload(authentication, request, organizationId, workspaceId, jobId, null,
                body -> storageTypeService.uploadStateHistoryRaw(organizationId, workspaceId, historyId, body));
    }

    @PutMapping("/step/{stepId}/artifacts")
    public ResponseEntity<Object> uploadArtifacts(Authentication authentication, HttpServletRequest request,
                                                  @PathVariable String organizationId, @PathVariable String workspaceId,
                                                  @PathVariable String jobId, @PathVariable String stepId) throws IOException {
        return upload(authentication, request, organizationId, workspaceId, jobId, stepId,
                body -> storageTypeService.uploadPlanArtifacts(organizationId, workspaceId, jobId, stepId, body));
    }

    @GetMapping("/step/{stepId}/artifacts")
    public ResponseEntity<byte[]> getArtifacts(Authentication authentication, @PathVariable String organizationId,
                                               @PathVariable String workspaceId, @PathVariable String jobId,
                                               @PathVariable String stepId) {
        ExecutorRequestAccess.Result access = read(authentication, organizationId, workspaceId, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        return ExecutorPayloads.serve(storageTypeService.getPlanArtifacts(organizationId, workspaceId, jobId, stepId));
    }

    @DeleteMapping("/artifacts")
    public ResponseEntity<Object> deleteArtifacts(Authentication authentication, @PathVariable String organizationId,
                                                  @PathVariable String workspaceId, @PathVariable String jobId) {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.JOB_WRITE, organizationId, workspaceId, jobId, null);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        storageTypeService.deleteJobArtifacts(organizationId, workspaceId, Integer.parseInt(jobId));
        return ResponseEntity.noContent().build();
    }

    // Every write here is a job-level write (the job is executing); a step in the path must be one of the job's.
    private ResponseEntity<Object> upload(Authentication authentication, HttpServletRequest request,
                                          String organizationId, String workspaceId, String jobId, String stepId,
                                          Store store) throws IOException {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.JOB_WRITE, organizationId, workspaceId, jobId, stepId);
        if (!access.allowed()) {
            return ResponseEntity.status(access.denied()).build();
        }
        ExecutorPayloads.Payload payload = executorPayloads.read(request);
        if (!payload.accepted()) {
            return payload.refusal();
        }
        store.save(payload.body());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    private ExecutorRequestAccess.Result read(Authentication authentication, String organizationId,
                                              String workspaceId, String jobId, String stepId) {
        return executorRequestAccess.check(authentication, ExecutorRequestAccess.Kind.READ, organizationId,
                workspaceId, jobId, stepId);
    }

    // A malformed history id is a bad request, but only for a caller that may write here at all.
    private ResponseEntity<Object> badSegmentOrDenied(Authentication authentication, String organizationId,
                                                      String workspaceId, String jobId) {
        ExecutorRequestAccess.Result access = executorRequestAccess.check(authentication,
                ExecutorRequestAccess.Kind.JOB_WRITE, organizationId, workspaceId, jobId, null);
        return ResponseEntity.status(access.allowed() ? HttpStatus.BAD_REQUEST : access.denied()).build();
    }
}
