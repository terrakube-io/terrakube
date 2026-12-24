package io.terrakube.executor.service.mode.online;

import feign.FeignException;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.Job;
import io.terrakube.client.model.organization.job.step.Step;
import io.terrakube.client.model.organization.workspace.Workspace;
import io.terrakube.client.model.response.Response;
import io.terrakube.client.model.response.ResponseWithInclude;
import io.terrakube.executor.configuration.security.BootstrapClaimAuthenticationFilter;
import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.executor.ExecutorJob;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.JobContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Objects;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/terraform-rs")
@Slf4j
public class OnlineModeServiceImpl {

    private static final Set<String> DISPATCHABLE_JOB_STATUSES = Set.of(
            "pending",
            "approved",
            "queue",
            "running",
            "rejected"
    );

    private enum VerificationResult {
        VALID,
        MISMATCH,
        LOOKUP_ERROR
    }

    ExecutorJob executorJob;
    ExecutorCapacityGate executorCapacityGate;
    ApplicationEventPublisher eventPublisher;
    TerrakubeClient terrakubeClient;
    private ExecutorTokenManager executorTokenManager;

    @Autowired
    public OnlineModeServiceImpl(
            ExecutorJob executorJob,
            ExecutorCapacityGate executorCapacityGate,
            ApplicationEventPublisher eventPublisher,
            TerrakubeClient terrakubeClient) {
        this.executorJob = Objects.requireNonNull(executorJob, "executorJob must not be null");
        this.executorCapacityGate = Objects.requireNonNull(executorCapacityGate, "executorCapacityGate must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.terrakubeClient = Objects.requireNonNull(terrakubeClient, "terrakubeClient must not be null");
    }

    @Autowired(required = false)
    public void setExecutorTokenManager(ExecutorTokenManager executorTokenManager) {
        this.executorTokenManager = executorTokenManager;
    }

    public ResponseEntity<TerraformJob> terraformJob(TerraformJob terraformJob) {
        return terraformJob(terraformJob, null);
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TerraformJob> terraformJob(
            @RequestBody(required = false) TerraformJob bodyJob,
            HttpServletRequest request) {
        TerraformJob terraformJob = bodyJob;
        if (request != null
                && request.getAttribute(BootstrapClaimAuthenticationFilter.CLAIMED_JOB_ATTR) instanceof TerraformJob claimedJob) {
            terraformJob = claimedJob;
        }
        if (terraformJob == null) {
            return new ResponseEntity<>(HttpStatus.BAD_REQUEST);
        }
        log.debug("Received terraform job {}", terraformJob);

        if (!executorCapacityGate.tryAcquire()) {
            log.warn("Rejecting job for Organization {} Workspace {}: this pod is already running a job",
                    terraformJob.getOrganizationId(), terraformJob.getWorkspaceId());
            return new ResponseEntity<>(HttpStatus.SERVICE_UNAVAILABLE);
        }

        boolean handedOff = false;
        try {
            if (executorTokenManager != null
                    && terraformJob.getExecutorServiceToken() != null
                    && !terraformJob.getExecutorServiceToken().isBlank()) {
                executorTokenManager.register(terraformJob);
            }

            publishReadiness(ReadinessState.REFUSING_TRAFFIC);
            JobContextHolder.set(terraformJob);
            try {
                VerificationResult verification = verifyJobIdentity(terraformJob);
                if (verification == VerificationResult.MISMATCH) {
                    return new ResponseEntity<>(HttpStatus.FORBIDDEN);
                }
                if (verification == VerificationResult.LOOKUP_ERROR) {
                    return new ResponseEntity<>(HttpStatus.SERVICE_UNAVAILABLE);
                }
                updateWorkspaceFolder(terraformJob);
            } finally {
                JobContextHolder.clear();
            }
            executorJob.createJob(terraformJob);
            handedOff = true;
        } finally {
            if (!handedOff) {
                releaseGateAndAcceptTraffic();
            }
        }
        // Empty 202 body: PersistentExecutorService reads a bodyless entity, and serializing
        // terraformJob here races @Async SetupWorkspaceImpl mutating environmentVariables while
        // unnecessarily echoing secrets and large payloads back over the wire.
        return new ResponseEntity<>(HttpStatus.ACCEPTED);
    }

    private void releaseGateAndAcceptTraffic() {
        if (executorTokenManager != null) {
            executorTokenManager.clear();
        }
        // Publish ACCEPTING_TRAFFIC before releasing the capacity gate so a newly admitted
        // request cannot have its REFUSING_TRAFFIC state overwritten by this rejecting thread.
        publishReadiness(ReadinessState.ACCEPTING_TRAFFIC);
        executorCapacityGate.release();
    }

    private VerificationResult verifyJobIdentity(TerraformJob terraformJob) {
        if (terraformJob == null
                || isBlank(terraformJob.getOrganizationId())
                || isBlank(terraformJob.getWorkspaceId())
                || isBlank(terraformJob.getJobId())) {
            log.warn("Rejecting terraform job with missing organizationId, workspaceId, or jobId");
            return VerificationResult.MISMATCH;
        }
        try {
            ResponseWithInclude<Job, Step> jobResponse = terrakubeClient.getJobById(
                    terraformJob.getOrganizationId(), terraformJob.getJobId());
            if (jobResponse == null || jobResponse.getData() == null) {
                log.warn("Rejecting job {}: not found in organization {}",
                        terraformJob.getJobId(), terraformJob.getOrganizationId());
                return VerificationResult.MISMATCH;
            }
            Job job = jobResponse.getData();
            if (job.getId() != null && !terraformJob.getJobId().equals(job.getId())) {
                log.warn("Rejecting job {}: API returned mismatched job id {}",
                        terraformJob.getJobId(), job.getId());
                return VerificationResult.MISMATCH;
            }
            String actualWorkspaceId = job.getRelationships() != null
                    && job.getRelationships().getWorkspace() != null
                    && job.getRelationships().getWorkspace().getData() != null
                    ? job.getRelationships().getWorkspace().getData().getId()
                    : null;
            if (!terraformJob.getWorkspaceId().equals(actualWorkspaceId)) {
                log.warn("Rejecting job {}: workspaceId {} does not match authoritative workspace {}",
                        terraformJob.getJobId(), terraformJob.getWorkspaceId(), actualWorkspaceId);
                return VerificationResult.MISMATCH;
            }
            if (job.getRelationships() != null
                    && job.getRelationships().getOrganization() != null
                    && job.getRelationships().getOrganization().getData() != null
                    && job.getRelationships().getOrganization().getData().getId() != null
                    && !terraformJob.getOrganizationId().equals(
                            job.getRelationships().getOrganization().getData().getId())) {
                log.warn("Rejecting job {}: organizationId {} does not match authoritative organization {}",
                        terraformJob.getJobId(), terraformJob.getOrganizationId(),
                        job.getRelationships().getOrganization().getData().getId());
                return VerificationResult.MISMATCH;
            }
            String status = job.getAttributes() != null ? job.getAttributes().getStatus() : null;
            if (status == null || !DISPATCHABLE_JOB_STATUSES.contains(status)) {
                log.warn("Rejecting job {}: authoritative status '{}' is not dispatchable",
                        terraformJob.getJobId(), status);
                return VerificationResult.MISMATCH;
            }
            // DISPATCHABLE_JOB_STATUSES includes "queue"/"running" at the job level, whereas
            // TclService.getPendingSteps only ever dispatches steps in "pending" status and
            // JobReconciliationSweep fails expired queue/running jobs rather than re-sending them.
            // Intentionally fails open when `included` is absent or omits the step for compatibility
            // with API responses that do not include step resources.
            if (!"rejected".equals(status) && terraformJob.getStepId() != null && jobResponse.getIncluded() != null) {
                for (Step step : jobResponse.getIncluded()) {
                    if ("step".equals(step.getType()) && terraformJob.getStepId().equals(step.getId())
                            && step.getAttributes() != null && !"pending".equals(step.getAttributes().getStatus())) {
                        log.warn("Rejecting job {} step {}: authoritative step status '{}' is not pending",
                                terraformJob.getJobId(), terraformJob.getStepId(), step.getAttributes().getStatus());
                        return VerificationResult.MISMATCH;
                    }
                }
            }
            return VerificationResult.VALID;
        } catch (FeignException.NotFound e) {
            log.warn("Rejecting job {}: not found in organization {} (HTTP 404)",
                    terraformJob.getJobId(), terraformJob.getOrganizationId());
            return VerificationResult.MISMATCH;
        } catch (Exception e) {
            log.warn("Deferring job {} in organization {}: failed to verify job identity against API: {}",
                    terraformJob.getJobId(), terraformJob.getOrganizationId(), e.getMessage());
            return VerificationResult.LOOKUP_ERROR;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private void updateWorkspaceFolder(TerraformJob terraformJob) {
        try {
            Response<Workspace> workspaceResponse = terrakubeClient.getWorkspaceById(terraformJob.getOrganizationId(), terraformJob.getWorkspaceId());
            if (workspaceResponse != null && workspaceResponse.getData() != null && workspaceResponse.getData().getAttributes() != null) {
                String trustedFolder = workspaceResponse.getData().getAttributes().getFolder();
                if (trustedFolder != null) {
                    terraformJob.setFolder(trustedFolder);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to fetch trusted workspace folder for workspace {}: {}", terraformJob.getWorkspaceId(), e.getMessage());
        }
    }

    private void publishReadiness(ReadinessState state) {
        try {
            AvailabilityChangeEvent.publish(eventPublisher, this, state);
        } catch (Exception e) {
            log.error("Failed to publish readiness state {}: {}", state, e.getMessage());
        }
    }
}
