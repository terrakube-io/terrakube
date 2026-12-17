package io.terrakube.api.plugin.scheduler;

import io.terrakube.api.plugin.vcs.PrCommentService;
import io.terrakube.api.plugin.vcs.WebhookService;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Both Quartz expiry paths and normal completion must finish the PR before deleting the trigger. */
@Service
@RequiredArgsConstructor
@Slf4j
public class PrJobCompletion {
    private final PrCommentService comments;
    private final WorkspaceRepository workspaces;

    public void complete(Job job) {
        complete(job, null);
    }

    public void complete(Job job, String expiryReason) {
        Workspace workspace = job.getWorkspace();
        if (workspace == null || job.getPrNumber() == null || job.getPrNumber() == 0) return;
        try {
            comments.acknowledgeCompletion(job);
        } catch (Exception e) {
            log.warn("Could not acknowledge PR command for job {}", job.getId(), e);
        }
        try {
            if (!job.isAutoApply()) {
                comments.postPlanResult(job);
            } else if (expiryReason != null) {
                comments.postExpiredApplyResult(job, expiryReason);
            } else {
                comments.postApplyResult(job);
            }
        } catch (Exception e) {
            log.warn("Could not publish PR result for job {}", job.getId(), e);
        }

        // A gated apply can fail even before its first review prompt. It has no lock
        // until approval, even if the workspace is locked for another run of this PR.
        if (!job.isAutoApply()) return;
        if (job.getPlanApprovedCommit() == null
                && (workspace.isRequireApproveToPlan() || job.isPlanApprovalPending())) return;
        String description = WebhookService.buildPrApplyLockDescription(job.getPrNumber());
        if (workspaces.releasePrApplyLock(workspace.getId(), description, job.getId(), job.getPrNumber(),
                JobStatus.holdingTheQueue()) == 1) {
            workspace.setLocked(false);
            workspace.setLockDescription(null);
        }
    }
}
