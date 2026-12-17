package io.terrakube.api.plugin.execution;

import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.plugin.policy.PolicyBlocksApprovalException;
import io.terrakube.api.plugin.vcs.WebhookService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JobCreationWriter {
    private final OrganizationRepository organizationRepository;
    private final JobRepository jobRepository;
    private final WorkspaceRepository workspaceRepository;

    @Transactional
    public Job create(Job job) {
        lock(job);
        return jobRepository.save(job);
    }

    @Transactional
    public Job createPrApply(Job job, String lockDescription) {
        lock(job);
        Job saved = jobRepository.save(job);
        // A request for review cannot own the workspace while it waits.
        if (!job.getWorkspace().isRequireApproveToPlan()) lockForApply(job, lockDescription);
        return saved;
    }

    // Called inside the approval transaction. Serialize with job creation and other plan
    // approvals so a late approval cannot run ahead of a newer run already using the workspace.
    @Transactional
    public void admitPlan(Job job) {
        lock(job);
        // Check under the workspace lock, even if the scheduler hasn't retired this request yet.
        if (!job.isPolicyEvaluationOnly() && (job.getPrNumber() == null || job.getPrNumber() == 0)
                && (TclService.isPlanOnlyRequest(job)
                    ? workspaceRepository.existsByIdAndLatestPlanOnlyRequestIdGreaterThan(job.getWorkspace().getId(), job.getId())
                    : workspaceRepository.existsByIdAndLatestPlanRequestIdGreaterThan(job.getWorkspace().getId(), job.getId()))) {
            throw new PolicyBlocksApprovalException("A newer plan request superseded this run. Review the latest run.");
        }
        if (jobRepository.countConflictingRuns(job.getWorkspace(), job.getId(), job.isAutoApply(),
                JobStatus.holdingTheQueue()) > 0) {
            throw new PolicyBlocksApprovalException("Another run needs the workspace. Retry approval after it finishes.");
        }
        if (job.isAutoApply()) {
            if (workspaceRepository.existsByIdAndLockedTrue(job.getWorkspace().getId())) {
                throw new PolicyBlocksApprovalException("Unlock the workspace before approving this run.");
            }
            workspaceRepository.advancePlanRequest(job.getWorkspace().getId(), job.getId());
            lockForApply(job, WebhookService.buildPrApplyLockDescription(job.getPrNumber()));
        }
    }

    private void lockForApply(Job job, String lockDescription) {
        if (workspaceRepository.updateLockState(job.getWorkspace().getId(), true, lockDescription) != 1) {
            throw new IllegalStateException("Could not lock the workspace for the PR apply job");
        }
        job.getWorkspace().setLocked(true);
        job.getWorkspace().setLockDescription(lockDescription);
    }

    @Transactional
    public Job activate(Job job) {
        lock(job);
        return jobRepository.save(job);
    }

    public void lock(Job job) {
        if (job.getWorkspace() == null || job.getWorkspace().getOrganization() == null
                || job.getWorkspace().getOrganization().getId() == null) {
            throw new IllegalArgumentException("A job must have a workspace in an organization");
        }
        if (job.getOrganization() == null
                || !job.getWorkspace().getOrganization().getId().equals(job.getOrganization().getId())) {
            throw new IllegalArgumentException("The job and workspace must belong to the same organization");
        }
        organizationRepository.lockForJobCreation(job.getWorkspace().getOrganization().getId())
                .orElseThrow(() -> new IllegalArgumentException("The job organization does not exist"));
        var currentOrganizationId = workspaceRepository.lockOrganizationId(job.getWorkspace().getId())
                .orElseThrow(() -> new IllegalArgumentException("The job workspace does not exist"));
        if (!currentOrganizationId.equals(job.getOrganization().getId())) {
            throw new IllegalStateException("The workspace changed organization while the job was being created");
        }
    }
}
