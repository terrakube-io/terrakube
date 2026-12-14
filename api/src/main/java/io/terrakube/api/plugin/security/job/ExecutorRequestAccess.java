package io.terrakube.api.plugin.security.job;

import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.step.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Who may send the objects an executor without storage access routes through the API (step output, plan, state
 * history, plan artifacts, spooled context, heartbeat). Only the executor service token, and only for the job it
 * names ({@link ExecutorServiceScope}): a step runner token, a PAT or a user token is refused.
 *
 * <ul>
 *   <li>{@link Kind#STEP_WRITE}: the token names the job and the step ({@code coversStepUpdate}).</li>
 *   <li>{@link Kind#JOB_WRITE}: the token names the job and the job is executing ({@code coversJobUpdate}).</li>
 *   <li>{@link Kind#READ}: the token's job runs in the workspace of the path ({@code coversWorkspaceInOrganization});
 *       a policy drift evaluation reads the plan of another job of the same workspace.</li>
 * </ul>
 *
 * The path has to hold together whatever the token: the job belongs to the organization (and the workspace)
 * of the path and the step to the job, or the answer is 404.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExecutorRequestAccess {

    public enum Kind { STEP_WRITE, JOB_WRITE, READ }

    private static final Pattern JOB_ID = Pattern.compile("^[1-9][0-9]{0,9}$");

    /** {@code denied} is the status to answer with, null when the request may go on. */
    public record Result(HttpStatus denied, String organizationId) {
        public boolean allowed() {
            return denied == null;
        }
    }

    private final ExecutorServiceScope executorServiceScope;
    private final JobRepository jobRepository;
    private final StepRepository stepRepository;

    /**
     * @param organizationId the organization of the path, null when the path has none (the job's is used)
     * @param workspaceId    the workspace of the path, null when the path has none
     * @param stepId         the step of the path, null when the path has none
     */
    @Transactional(readOnly = true)
    public Result check(Authentication authentication, Kind kind, String organizationId, String workspaceId,
                        String jobId, String stepId) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            return deny(HttpStatus.UNAUTHORIZED);
        }
        Map<String, Object> claims = jwt.getTokenAttributes();
        if (!ExecutorServiceScope.isExecutorService(claims)) {
            log.warn("Executor storage request for job {} refused: not the executor service token", jobId);
            return deny(HttpStatus.FORBIDDEN);
        }
        if ((organizationId != null && !isUuid(organizationId)) || (workspaceId != null && !isUuid(workspaceId))
                || (stepId != null && !isUuid(stepId)) || jobId == null || !JOB_ID.matcher(jobId).matches()) {
            return deny(HttpStatus.BAD_REQUEST);
        }
        int job;
        try {
            job = Integer.parseInt(jobId);
        } catch (NumberFormatException e) {
            return deny(HttpStatus.BAD_REQUEST);
        }

        boolean inScope = kind == Kind.READ
                ? organizationId != null && workspaceId != null
                        && executorServiceScope.coversWorkspaceInOrganization(claims, organizationId, workspaceId)
                : executorServiceScope.coversJob(claims, job);
        if (!inScope) {
            log.warn("Executor service token for job {} refused for job {}", claims.get("jobId"), jobId);
            return deny(HttpStatus.FORBIDDEN);
        }

        Job found = jobRepository.findById(job).orElse(null);
        if (found == null || found.getOrganization() == null
                || (organizationId != null && !organizationId.equals(found.getOrganization().getId().toString()))
                || (workspaceId != null && (found.getWorkspace() == null
                        || !workspaceId.equals(found.getWorkspace().getId().toString())))) {
            return deny(HttpStatus.NOT_FOUND);
        }
        Step step = null;
        if (stepId != null) {
            step = stepRepository.findById(UUID.fromString(stepId)).orElse(null);
            if (step == null || step.getJob() == null || step.getJob().getId() != job) {
                return deny(HttpStatus.NOT_FOUND);
            }
        }

        boolean mayWrite = switch (kind) {
            case STEP_WRITE -> executorServiceScope.coversStepUpdate(claims, step);
            case JOB_WRITE -> executorServiceScope.coversJobUpdate(claims, found);
            case READ -> true;
        };
        if (!mayWrite) {
            log.warn("Executor service token for job {} refused a {} on job {} (status {})", claims.get("jobId"), kind,
                    jobId, found.getStatus());
            return deny(HttpStatus.FORBIDDEN);
        }
        return new Result(null, found.getOrganization().getId().toString());
    }

    public static boolean isUuid(String value) {
        if (value == null || value.length() != 36) {
            return false;
        }
        try {
            // Canonical (lower case) only: the value becomes part of a storage key.
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Result deny(HttpStatus status) {
        return new Result(status, null);
    }
}
