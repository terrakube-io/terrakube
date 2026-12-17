package io.terrakube.api.rs.hooks.job;

import java.util.Optional;
import java.util.Set;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.plugin.execution.JobRightForbiddenException;
import io.terrakube.api.plugin.execution.JobRunRights;
import io.terrakube.api.plugin.policy.PolicyApprovalGuard;
import io.terrakube.api.plugin.policy.PolicyBlocksApprovalException;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.security.audit.JobApprovalService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
@RequiredArgsConstructor
public class JobApprovalHook implements LifeCycleHook<Job> {
    public static final String PLAN_DECISION_HEADER = "X-Terrakube-Plan-Decision";

    private final JobApprovalService jobApprovalService;
    private final PolicyApprovalGuard policyApprovalGuard;
    private final TclService tclService;
    private final JobRunRights rights;
    private final JobCreationWriter writer;

    // What the executor reports about the job it runs (UpdateJobStatusImpl): it started, it finished one way
    // or the other, it goes back to wait for its next step, or its plan has to be approved first.
    static final Set<JobStatus> REPORTED_BY_THE_EXECUTOR = Set.of(JobStatus.running, JobStatus.pending,
            JobStatus.completed, JobStatus.failed, JobStatus.waitingApproval);

    // The statuses a job has while one of its steps is with an executor. In every other status nothing is
    // executing, so there is nothing for an executor to report.
    static final Set<JobStatus> WHILE_AN_EXECUTOR_RUNS_IT = ExecutorServiceScope.WHILE_AN_EXECUTOR_RUNS_IT;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Job job, RequestScope scope,
            Optional<ChangeSpec> changes) {
        if (phase != TransactionPhase.PRECOMMIT) {
            return;
        }
        if (operation == Operation.CREATE) {
            // A job that is created as approved would skip the approval, and with it the policy checks,
            // and any other non-pending initial status could forge terminal or intermediate lifecycle states.
            if (!JobStatus.pending.equals(job.getStatus())) {
                if (JobStatus.approved.equals(job.getStatus())) {
                    throw new PolicyBlocksApprovalException(
                            "A job cannot be created as approved: it is approved while it waits for approval.");
                }
                throw new PolicyBlocksApprovalException(String.format(
                        "A job cannot be created with status '%s': new jobs must start as pending.",
                        job.getStatus()));
            }
            return;
        }
        if (operation != Operation.UPDATE) {
            return;
        }
        // A cancelled job stays cancelled. An executor that was handed the job just before the cancel still
        // reports it running and then finished; accepting that would bring the cancelled run back.
        Optional<ChangeSpec> fromCancelled = changes
                .filter(change -> "status".equals(change.getFieldName()))
                .filter(change -> JobStatus.cancelled.equals(change.getOriginal()))
                .filter(change -> !JobStatus.cancelled.equals(change.getModified()));
        if (fromCancelled.isPresent()) {
            throw new JobCancelledException(String.format(
                    "Job %d is cancelled and cannot be moved to status '%s'.",
                    job.getId(), fromCancelled.get().getModified()));
        }
        // An internal token reports how a run goes: the executor daemon moves its job between the statuses of
        // a run that is executing. Approving, rejecting or cancelling a run is a decision of a person (or of an
        // API token that stands for a team), so no internal token makes it, whatever the field permission
        // allows. The same holds for taking a run out of a status it is held in: a job that waits for approval
        // goes on when it is approved, not when a token reports it pending, which would send its apply to an
        // executor past the approval and the policy checks.
        Optional<ChangeSpec> statusChange = changes.filter(change -> "status".equals(change.getFieldName()));
        if (statusChange.isPresent() && isInternalToken(scope)) {
            Object from = statusChange.get().getOriginal();
            Object to = statusChange.get().getModified();
            boolean executing = from instanceof JobStatus original && WHILE_AN_EXECUTOR_RUNS_IT.contains(original);
            boolean reported = to instanceof JobStatus modified && REPORTED_BY_THE_EXECUTOR.contains(modified);
            if (!executing || !reported) {
                throw new JobRightForbiddenException(String.format(
                        "Job %d cannot be moved from status '%s' to '%s' by an internal token: only a user can decide on a run.",
                        job.getId(), from, to));
            }
        }
        if (statusChange.isPresent() && JobStatus.waitingApproval.equals(statusChange.get().getOriginal())
                && (JobStatus.approved.equals(statusChange.get().getModified())
                    || JobStatus.rejected.equals(statusChange.get().getModified()))) {
            checkPlanDecision(job, scope);
        }
        Optional<ChangeSpec> approval = changes
                .filter(change -> "status".equals(change.getFieldName()))
                .filter(change -> JobStatus.approved.equals(change.getModified()));
        if (approval.isEmpty()) {
            return;
        }
        // The approve permission of a team does not look at where the job is, so a job that is still
        // planning could be approved past its policy checks. Only a job that waits can be approved.
        Object original = approval.get().getOriginal();
        if (!JobStatus.waitingApproval.equals(original)) {
            throw new PolicyBlocksApprovalException(String.format(
                    "Job %d cannot be approved from status '%s': only a job that is waiting for approval can be approved.",
                    job.getId(), original));
        }
        // Approving a run that destroys is allowing the destroy, so a team that may never destroy cannot do it.
        if (tclService.templateDestroys(job.getTemplateReference()) != TclService.Destroys.NO
                && !rights.canDestroy(scope.getUser(), job.getWorkspace())) {
            throw new JobRightForbiddenException(JobRunRights.approveDestroyRefusal(job.getWorkspace()));
        }
        if (job.isPlanApprovalPending()) {
            // Keep this distinct from apply approval, including the CLI's approvedAt check.
            writer.admitPlan(job);
            jobApprovalService.recordPlanApproval(job, (JwtAuthenticationToken) scope.getUser().getPrincipal());
            return;
        }
        // Before anything is recorded: a job whose policy evaluations still block it stays waiting.
        Optional<String> blockingReason = policyApprovalGuard.blockingReason(job);
        if (blockingReason.isPresent()) {
            throw new PolicyBlocksApprovalException(blockingReason.get());
        }
        jobApprovalService.recordApproval(job, (JwtAuthenticationToken) scope.getUser().getPrincipal());
    }

    // A single job can wait twice. Never interpret a delayed plan decision as an apply decision
    // (or an ordinary apply request as permission to start a plan).
    private void checkPlanDecision(Job job, RequestScope scope) {
        String decision = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
                ? request.getRequest().getHeader(PLAN_DECISION_HEADER) : null;
        if (!job.isPlanApprovalPending() && decision == null) return;
        if (!job.isPlanApprovalPending() || job.getCommitId() == null
                || !(job.getId() + ":" + job.getCommitId()).equals(decision)) {
            throw new PolicyBlocksApprovalException("The plan approval request has changed. Reload the run and review the commit.");
        }
        if (!rights.canApprove(scope.getUser(), job.getWorkspace())) {
            throw new JobRightForbiddenException("Deciding on a plan requires the workspace approve permission.");
        }
    }

    // Fails closed: a request whose identity cannot be read is treated like an internal token.
    private static boolean isInternalToken(RequestScope scope) {
        if (scope == null || scope.getUser() == null
                || !(scope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)) {
            return true;
        }
        return InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL;
    }
}
