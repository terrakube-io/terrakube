package io.terrakube.api.plugin.scheduler.drift;

import java.util.Date;
import java.util.Objects;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.terrakube.api.plugin.notification.DriftNotificationService;
import io.terrakube.api.plugin.notification.payload.DriftNotificationSummary;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;

/**
 * Drift is when what is deployed no longer matches the code. Terrakube finds it by running a plan on a schedule or an
 * automated/on-demand workspace drift run, so a plan-only run triggered by {@link JobVia#SCHEDULE} or
 * {@link JobVia#WORKSPACE_DRIFT} is a drift check, and when its plan has changes the workspace is drifted.
 * A run of any other kind, including a scheduled apply, says nothing about drift and is left alone.
 *
 * <p>Called when a run has finished well, with the plan counts recorded (or {@code planChanges} as a fallback for
 * {@link JobVia#WORKSPACE_DRIFT}). A run that failed, even after it streamed a plan, says nothing about drift status:
 * an unknown result must not turn a drifted workspace clean, and a plan cut short would show fewer changes than there
 * are. For {@link JobVia#WORKSPACE_DRIFT} failures, consecutive failure tracking can auto-pause automated checks.
 */
@Slf4j
@Service
public class DriftCheckService {

    public static final String DRIFTED = "drifted";
    public static final String CLEAN = "clean";
    public static final int DEFAULT_AUTO_PAUSE_THRESHOLD = 5;

    private final JobRepository jobRepository;
    private final WorkspaceRepository workspaceRepository;
    private final int autoPauseThreshold;

    @Autowired(required = false)
    private WorkspaceDriftDispatchService workspaceDriftDispatchService;

    @Autowired(required = false)
    private DriftNotificationService driftNotificationService;

    @PersistenceContext
    private EntityManager entityManager;

    public DriftCheckService(JobRepository jobRepository, WorkspaceRepository workspaceRepository) {
        this(jobRepository, workspaceRepository, DEFAULT_AUTO_PAUSE_THRESHOLD, null, null);
    }

    @Autowired
    public DriftCheckService(
            JobRepository jobRepository,
            WorkspaceRepository workspaceRepository,
            @Value("${io.terrakube.workspace.drift.autoPauseThreshold:" + DEFAULT_AUTO_PAUSE_THRESHOLD + "}") int autoPauseThreshold) {
        this(jobRepository, workspaceRepository, autoPauseThreshold, null, null);
    }

    public DriftCheckService(
            JobRepository jobRepository,
            WorkspaceRepository workspaceRepository,
            int autoPauseThreshold,
            WorkspaceDriftDispatchService workspaceDriftDispatchService) {
        this(jobRepository, workspaceRepository, autoPauseThreshold, workspaceDriftDispatchService, null);
    }

    public DriftCheckService(
            JobRepository jobRepository,
            WorkspaceRepository workspaceRepository,
            int autoPauseThreshold,
            WorkspaceDriftDispatchService workspaceDriftDispatchService,
            DriftNotificationService driftNotificationService) {
        this.jobRepository = jobRepository;
        this.workspaceRepository = workspaceRepository;
        this.autoPauseThreshold = autoPauseThreshold;
        this.workspaceDriftDispatchService = workspaceDriftDispatchService;
        this.driftNotificationService = driftNotificationService;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(int jobId) {
        Job job = jobRepository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }
        if (job.getStatus() != JobStatus.completed && job.getStatus() != JobStatus.noChanges) {
            return;
        }
        boolean isSchedule = JobVia.SCHEDULE.getValue().equals(job.getVia());
        boolean isWorkspaceDrift = JobVia.WORKSPACE_DRIFT.getValue().equals(job.getVia());
        boolean isWorkspaceRemediate = JobVia.WORKSPACE_DRIFT_REMEDIATE.getValue().equals(job.getVia());
        if (isWorkspaceRemediate) {
            Workspace workspace = job.getWorkspace();
            if (workspace != null) {
                int recorded = workspaceRepository.updateDrift(workspace.getId(), CLEAN, null, new Date(),
                        job.getId(), 0, 0, 0);
                if (recorded > 0) {
                    log.info("Cleared drift status to clean after auto-remediation job {} on workspace {}",
                            job.getId(), workspace.getName());
                }
            }
            return;
        }
        if (!isSchedule && !isWorkspaceDrift) {
            return;
        }
        if (!TclService.isDriftCheckFlow(job.getTcl())) {
            return;
        }
        if (job.isRefreshOnly()) {
            // A refresh-only plan lists no resource changes, so it cannot tell drift from none.
            return;
        }
        Workspace workspace = job.getWorkspace();
        if (workspace == null) {
            return;
        }

        boolean hasCounts = job.getPlanAdd() != null && job.getPlanChange() != null && job.getPlanDestroy() != null;
        if (!hasCounts && !isWorkspaceDrift) {
            return;
        }

        if (job.getDriftResult() != null) {
            // Allow late counts arriving via spool recovery to backfill only the count columns on the same job.
            if (isWorkspaceDrift && hasCounts && Objects.equals(workspace.getDriftJobId(), job.getId())
                    && workspace.getDriftAdd() == null) {
                int backfilled = workspaceRepository.backfillDriftCounts(
                        workspace.getId(),
                        job.getId(),
                        job.getPlanAdd(),
                        job.getPlanChange(),
                        job.getPlanDestroy());
                if (backfilled > 0) {
                    log.info("Backfilled drift resource counts for workspace {} (job {})", workspace.getName(),
                            job.getId());
                }
            }
            return;
        }

        boolean drifted = hasCounts
                ? (job.getPlanAdd() + job.getPlanChange() + job.getPlanDestroy() > 0)
                : job.isPlanChanges();
        Integer driftAdd = hasCounts ? job.getPlanAdd() : null;
        Integer driftChange = hasCounts ? job.getPlanChange() : null;
        Integer driftDestroy = hasCounts ? job.getPlanDestroy() : null;
        Date now = new Date();

        if (jobRepository.markDriftResultIfUnset(job.getId(), drifted ? "drift" : "clean") == 0) {
            if (isWorkspaceDrift && hasCounts) {
                int backfilled = workspaceRepository.backfillDriftCounts(
                        workspace.getId(),
                        job.getId(),
                        driftAdd,
                        driftChange,
                        driftDestroy);
                if (backfilled > 0) {
                    log.info("Backfilled drift resource counts after claim race for workspace {} (job {})",
                            workspace.getName(), job.getId());
                }
            } else {
                log.info("Drift check of job {} on workspace {} ignored: already recorded", job.getId(),
                        workspace.getName());
            }
            return;
        }

        // Serialize concurrent record() calls and refresh committed state under PESSIMISTIC_WRITE
        // so Hibernate's L1 cache cannot supply stale driftStatus/counts/driftFirstSeen from before the lock.
        Workspace lockedWorkspace = lockAndRefreshWorkspace(workspace);
        String previousStatus = lockedWorkspace.getDriftStatus();
        Integer previousAdd = lockedWorkspace.getDriftAdd();
        Integer previousChange = lockedWorkspace.getDriftChange();
        Integer previousDestroy = lockedWorkspace.getDriftDestroy();

        // Drift is first seen when the workspace goes from clean (or never checked) to drifted, and stays that date
        // for as long as it keeps drifting.
        Date firstSeen = null;
        if (drifted) {
            boolean alreadyDrifted = DRIFTED.equals(previousStatus) && lockedWorkspace.getDriftFirstSeen() != null;
            firstSeen = alreadyDrifted ? lockedWorkspace.getDriftFirstSeen()
                    : (job.getCreatedDate() != null ? job.getCreatedDate() : now);
        }
        String status = drifted ? DRIFTED : CLEAN;

        // Only the columns above are written, and the entities loaded here are left untouched: a change made to them
        // would be flushed as an update of the whole row and could write back a status the executor changed meanwhile.
        int recorded = workspaceRepository.updateDrift(lockedWorkspace.getId(), status, firstSeen, now, job.getId(),
                driftAdd, driftChange, driftDestroy);
        if (recorded == 0) {
            log.info("Drift check of job {} on workspace {} ignored: a newer check is already recorded", job.getId(),
                    lockedWorkspace.getName());
            return;
        }
        log.info("Drift check of workspace {} (job {}): {}", lockedWorkspace.getName(), job.getId(), status);

        if (drifted && driftNotificationService != null) {
            boolean transitionedToDrifted = !DRIFTED.equals(previousStatus);
            boolean countsIncreased = previousAdd != null && previousChange != null && previousDestroy != null
                    && driftAdd != null && driftChange != null && driftDestroy != null
                    && (driftAdd > previousAdd || driftChange > previousChange || driftDestroy > previousDestroy);
            if (transitionedToDrifted || countsIncreased) {
                driftNotificationService.notifyDriftDetected(
                        job,
                        lockedWorkspace,
                        new DriftNotificationSummary(driftAdd, driftChange, driftDestroy, firstSeen));
            }
        }

        if (drifted && isWorkspaceDrift && lockedWorkspace.isDriftAutoRemediate()
                && workspaceDriftDispatchService != null) {
            triggerAutoRemediateAfterCommit(lockedWorkspace, job.getId());
        }
    }

    private void triggerAutoRemediateAfterCommit(Workspace workspace, int driftJobId) {
        Runnable dispatch = () -> {
            try {
                workspaceDriftDispatchService.dispatchAutoRemediateIfEligible(workspace, driftJobId);
            } catch (RuntimeException e) {
                log.warn("Failed to dispatch drift auto-remediation for workspace {} (job {}): {}",
                        workspace.getName(), driftJobId, e.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch.run();
                }
            });
        } else {
            dispatch.run();
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(int jobId) {
        Job job = jobRepository.findById(jobId).orElse(null);
        if (job == null || job.getStatus() != JobStatus.failed || job.getDriftResult() != null
                || !JobVia.WORKSPACE_DRIFT.getValue().equals(job.getVia())) {
            return;
        }
        if (!TclService.isDriftCheckFlow(job.getTcl()) || job.isRefreshOnly()) {
            return;
        }
        Workspace workspace = job.getWorkspace();
        if (workspace == null) {
            return;
        }
        if (jobRepository.markDriftResultIfUnset(job.getId(), "failed") == 0) {
            return;
        }
        int updated = workspaceRepository.recordDriftCheckFailure(workspace.getId(), autoPauseThreshold, job.getId());
        if (updated == 0) {
            log.info("Drift check failure of job {} on workspace {} ignored: a newer check is already recorded",
                    job.getId(), workspace.getName());
            return;
        }
        log.warn("Recorded workspace drift check failure for workspace {} (job {}); auto-pause threshold={}",
                workspace.getName(), job.getId(), autoPauseThreshold);
    }

    private Workspace lockAndRefreshWorkspace(Workspace workspace) {
        if (entityManager != null && entityManager.contains(workspace)) {
            entityManager.refresh(workspace, LockModeType.PESSIMISTIC_WRITE);
            return workspace;
        }
        return workspaceRepository.lockForUpdate(workspace.getId()).orElse(workspace);
    }
}
