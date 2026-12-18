package io.terrakube.api.plugin.security.token;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * What an executor service token may reach.
 *
 * <p>The executor daemon signs a short-lived token for every request it sends, and each token names the job
 * the request is about (the {@code jobId} claim, with {@code organizationId} and {@code stepId} when the
 * executor knows them). The token is good for that job, its steps, its workspace and its organization, and
 * for nothing else: a token that leaks cannot be replayed against another job, workspace or tenant. An
 * executor service token that names no job reaches nothing.
 *
 * <p>The workspace and the organization are read from the job row, never from the token, so a token cannot
 * claim a workspace its job does not belong to.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExecutorServiceScope {

    /**
     * The statuses a job has while one of its steps is with an executor: the ones a step is dispatched in
     * (pending, approved, queue) and running. In every other status nothing is executing, so there is nothing
     * for an executor to report and nothing for it to write.
     */
    public static final Set<JobStatus> WHILE_AN_EXECUTOR_RUNS_IT = Set.of(JobStatus.pending, JobStatus.approved,
            JobStatus.queue, JobStatus.running);

    private final JobRepository jobRepository;

    public static boolean isExecutorService(Map<String, Object> claims) {
        return InternalTokenClassifier.classify(claims) == InternalTokenType.EXECUTOR_SERVICE;
    }

    /** The job an executor service token is bound to, empty for every other token and for a token that names none. */
    public static OptionalInt boundJobId(Map<String, Object> claims) {
        if (!isExecutorService(claims)) {
            return OptionalInt.empty();
        }
        Object jobId = claims.get("jobId");
        if (jobId == null) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(jobId.toString().trim()));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    /** The job the token is bound to, when it exists and belongs to the organization the token names. */
    @Transactional(readOnly = true)
    public Optional<Job> boundJob(Map<String, Object> claims) {
        OptionalInt jobId = boundJobId(claims);
        if (jobId.isEmpty()) {
            return Optional.empty();
        }
        return jobRepository.findById(jobId.getAsInt()).filter(job -> organizationMatches(claims, job));
    }

    @Transactional(readOnly = true)
    public boolean coversJob(Map<String, Object> claims, Job job) {
        if (job == null) {
            return false;
        }
        OptionalInt jobId = boundJobId(claims);
        return jobId.isPresent() && jobId.getAsInt() == job.getId() && organizationMatches(claims, job);
    }

    @Transactional(readOnly = true)
    public boolean coversJob(Map<String, Object> claims, int jobId) {
        OptionalInt bound = boundJobId(claims);
        return bound.isPresent() && bound.getAsInt() == jobId && boundJob(claims).isPresent();
    }

    /**
     * Whether the token may change this job. It may while the job is executing, and not once the job waits for
     * approval or is finished: a token that is still valid then could otherwise change the plan, the commit or
     * the approvers of a run that is being reviewed, without touching its status.
     *
     * <p>What counts is the status the job had when the request read it. The request that completes a step
     * changes the status together with the other fields, and those are checked after the status was set.
     */
    @Transactional(readOnly = true)
    public boolean coversJobUpdate(Map<String, Object> claims, Job job) {
        if (!coversJob(claims, job)) {
            return false;
        }
        JobStatus status = job.getStatusWhenRead() != null ? job.getStatusWhenRead() : job.getStatus();
        return status != null && WHILE_AN_EXECUTOR_RUNS_IT.contains(status);
    }

    /**
     * Whether the token may change this step. A step is changed only by the request that reports on it, so
     * the token has to name the step as well as its job: a token for one step cannot complete another one,
     * such as the approval that follows a plan.
     */
    @Transactional(readOnly = true)
    public boolean coversStepUpdate(Map<String, Object> claims, Step step) {
        if (step == null || step.getId() == null || !coversJob(claims, step.getJob())) {
            return false;
        }
        Object stepId = claims.get("stepId");
        return stepId != null && step.getId().toString().equalsIgnoreCase(stepId.toString().trim());
    }

    @Transactional(readOnly = true)
    public boolean coversWorkspace(Map<String, Object> claims, Workspace workspace) {
        return workspace != null && coversWorkspace(claims, workspace.getId());
    }

    @Transactional(readOnly = true)
    public boolean coversWorkspace(Map<String, Object> claims, UUID workspaceId) {
        if (workspaceId == null) {
            return false;
        }
        return boundJob(claims)
                .map(Job::getWorkspace)
                .map(Workspace::getId)
                .filter(workspaceId::equals)
                .isPresent();
    }

    @Transactional(readOnly = true)
    public boolean coversWorkspace(Map<String, Object> claims, String workspaceId) {
        return coversWorkspace(claims, parse(workspaceId));
    }

    @Transactional(readOnly = true)
    public boolean coversOrganization(Map<String, Object> claims, UUID organizationId) {
        if (organizationId == null) {
            return false;
        }
        return boundJob(claims)
                .map(Job::getOrganization)
                .map(organization -> organization.getId())
                .filter(organizationId::equals)
                .isPresent();
    }

    @Transactional(readOnly = true)
    public boolean coversOrganization(Map<String, Object> claims, String organizationId) {
        return coversOrganization(claims, parse(organizationId));
    }

    /**
     * Whether the job of the token runs in this workspace of this organization. One lookup of the job for
     * the requests that name both, such as a state or a policy request.
     */
    @Transactional(readOnly = true)
    public boolean coversWorkspaceInOrganization(Map<String, Object> claims, String organizationId,
                                                 String workspaceId) {
        UUID organization = parse(organizationId);
        UUID workspace = parse(workspaceId);
        if (organization == null || workspace == null) {
            return false;
        }
        return boundJob(claims)
                .filter(job -> job.getWorkspace() != null && workspace.equals(job.getWorkspace().getId()))
                .filter(job -> job.getOrganization() != null && organization.equals(job.getOrganization().getId()))
                .isPresent();
    }

    // The claim is optional, but a token that carries it is refused for a job of another organization.
    private static boolean organizationMatches(Map<String, Object> claims, Job job) {
        Object organizationId = claims.get("organizationId");
        if (organizationId == null) {
            return true;
        }
        boolean matches = job.getOrganization() != null && job.getOrganization().getId() != null
                && job.getOrganization().getId().toString().equalsIgnoreCase(organizationId.toString().trim());
        if (!matches) {
            log.warn("Executor service token for job {} names organization {}, which is not the job's", job.getId(),
                    organizationId);
        }
        return matches;
    }

    private static UUID parse(String id) {
        if (id == null) {
            return null;
        }
        try {
            return UUID.fromString(id.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
