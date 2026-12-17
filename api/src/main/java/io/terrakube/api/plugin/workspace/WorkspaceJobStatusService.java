package io.terrakube.api.plugin.workspace;

import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Keeps {@code workspace.lastJobStatus} as the status of the run that holds the workspace's queue.
 * <p>
 * A workspace runs one job at a time and newer jobs wait behind an unfinished one. The status of whichever job
 * changed last is not what the workspace is doing: a run that waits for approval is still what the workspace
 * waits for when a newer run is created behind it as {@code pending}. So the status shown is the one of the
 * oldest job that is not finished. When every job is finished, it is the one of the latest run whose flow is not
 * only plans: a plan changes nothing, so it must not turn the workspace red or hide a failed apply.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceJobStatusService {

    private static final int RUN_PAGE_SIZE = 20;

    private final JobRepository jobRepository;
    private final WorkspaceRepository workspaceRepository;

    // Set by Spring, and not part of the constructor, so a service built by hand without it simply records no drift.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.terrakube.api.plugin.scheduler.drift.DriftCheckService driftCheckService;

    /** What the workspace shows: the status, and since when. */
    public record Shown(JobStatus status, Date date) {
    }

    /**
     * The status the workspace shows after {@code changed} was created or updated. The changed job is read from
     * memory (its status can be newer than its row), the other jobs from the database. {@code changed} has to
     * have an id already: it is compared with the ids of the other jobs, which is how their order is known.
     */
    public JobStatus statusFor(Job changed) {
        return shownFor(changed).status();
    }

    /**
     * Status and date the workspace shows after {@code changed} was created or updated.
     * <ul>
     *   <li>An older job that is not finished decides the status, and the date is the one of that job, so a run
     *   that has waited for approval for days does not look like it just changed because a newer run was
     *   queued behind it.</li>
     *   <li>When {@code changed} itself is the oldest unfinished job, or the latest finished one, the date is
     *   now.</li>
     *   <li>When every job is finished, the latest run whose flow is not only plans decides, even if an older
     *   one is the one that was updated (a late comment or callback on an old run must not bring its failed
     *   status back). Plans from pull requests, the CLI or drift checks change nothing, so they do not decide.
     *   A workspace that only ran plans shows its latest run.</li>
     * </ul>
     */
    public Shown shownFor(Job changed) {
        Date now = new Date(System.currentTimeMillis());
        Workspace workspace = changed.getWorkspace();
        if (workspace == null) {
            return new Shown(changed.getStatus(), now);
        }
        boolean changedHoldsTheQueue = changed.getStatus().holdsTheQueue();
        Optional<Job> olderUnfinished = jobRepository
                .findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(workspace, changed.getId(), JobStatus.holdingTheQueue())
                .filter(other -> !changedHoldsTheQueue || other.getId() < changed.getId());
        if (olderUnfinished.isPresent()) {
            return shownBy(olderUnfinished.get(), now);
        }
        if (changedHoldsTheQueue) {
            return new Shown(changed.getStatus(), now);
        }
        // Every job is finished. The latest run that could change the infrastructure decides: a plan, from a pull
        // request, the CLI or a drift check, changes nothing, so it must not turn the workspace red or hide a failed apply.
        Job latest = jobRepository.findFirstByWorkspaceOrderByIdDesc(workspace)
                .filter(job -> job.getId() > changed.getId())
                .orElse(changed);
        Job decides = TclService.isPlanOnlyFlow(latest.getTcl())
                ? latestRunThatCanChange(workspace, latest.getId(), changed).orElse(latest)
                : latest;
        return decides == changed ? new Shown(changed.getStatus(), now) : shownBy(decides, now);
    }

    /** The newest run below {@code belowId} whose flow is not only plans. {@code changed} is read from memory. */
    private Optional<Job> latestRunThatCanChange(Workspace workspace, int belowId, Job changed) {
        int below = belowId;
        while (true) {
            List<Job> page = jobRepository.findByWorkspaceAndIdLessThanOrderByIdDesc(
                    workspace, below, PageRequest.of(0, RUN_PAGE_SIZE));
            for (Job job : page) {
                Job run = job.getId() == changed.getId() ? changed : job;
                if (!TclService.isPlanOnlyFlow(run.getTcl())) {
                    return Optional.of(run);
                }
            }
            if (page.size() < RUN_PAGE_SIZE) {
                return Optional.empty();
            }
            below = page.get(page.size() - 1).getId();
        }
    }

    private static Shown shownBy(Job job, Date fallbackDate) {
        return new Shown(job.getStatus(), job.getUpdatedDate() != null ? job.getUpdatedDate() : fallbackDate);
    }

    /** Sets status and date on the workspace of {@code changed} and saves it. */
    public void refresh(Job changed) {
        Workspace workspace = changed.getWorkspace();
        if (workspace == null) {
            return;
        }
        recordDrift(changed);
        Shown shown = shownFor(changed);
        // A run that waits for approval is looked at again every 30 seconds. With the status unchanged the date
        // must stay the one of the change, or the workspace always reads "just now".
        Date current = workspace.getLastJobDate();
        if (shown.status() == workspace.getLastJobStatus() && current != null
                && changed.getCreatedDate() != null && !current.before(changed.getCreatedDate())) {
            return;
        }
        log.info("Updating last status for workspace {} to {} (job {} is {})", workspace.getName(), shown.status(),
                changed.getId(), changed.getStatus());
        workspace.setLastJobStatus(shown.status());
        workspace.setLastJobDate(shown.date());
        workspaceRepository.updateLastJobStatus(workspace.getId(), shown.status(), shown.date());
    }

    /** A scheduled or automated drift plan is a drift check. Failed workspace drift runs increment failure tracking. */
    private void recordDrift(Job changed) {
        if (driftCheckService == null) {
            return;
        }
        if (changed.getStatus() == JobStatus.failed) {
            if (changed.getDriftResult() != null || !JobVia.WORKSPACE_DRIFT.getValue().equals(changed.getVia())) {
                return;
            }
            try {
                driftCheckService.recordFailure(changed.getId());
            } catch (RuntimeException e) {
                log.warn("Could not record the drift failure of job {}: {}", changed.getId(), e.getMessage());
            }
            return;
        }
        if (changed.getStatus() != JobStatus.completed && changed.getStatus() != JobStatus.noChanges) {
            return;
        }
        boolean allowBackfill = changed.getDriftResult() != null
                && JobVia.WORKSPACE_DRIFT.getValue().equals(changed.getVia())
                && changed.getPlanAdd() != null;
        if (changed.getDriftResult() != null && !allowBackfill) {
            return;
        }
        try {
            driftCheckService.record(changed.getId());
        } catch (RuntimeException e) {
            log.warn("Could not record the drift check of job {}: {}", changed.getId(), e.getMessage());
        }
    }
}
