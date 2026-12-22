package io.terrakube.api.repository;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.rs.workspace.Workspace;

import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, Integer> {

    @Query("""
            select w.iacType, coalesce(j.resolvedTerraformVersion, w.terraformVersion),
                   max(j.updatedDate), count(distinct w.id)
              from job j join j.workspace w join j.step s
             where j.updatedDate >= :cutoff and w.deleted = false
               and (s.executionDurationMs is not null or s.status in
                    (io.terrakube.api.rs.job.JobStatus.completed, io.terrakube.api.rs.job.JobStatus.noChanges))
             group by w.iacType, coalesce(j.resolvedTerraformVersion, w.terraformVersion)
             order by max(j.updatedDate) desc, count(distinct w.id) desc, w.iacType,
                      coalesce(j.resolvedTerraformVersion, w.terraformVersion)
            """)
    List<Object[]> recentBinaries(@Param("cutoff") Date cutoff, Pageable page);

    /** Records what the plan of a run adds, changes and destroys, without writing back the rest of the run. */
    @Transactional
    @Modifying
    @Query("update job j set j.planAdd = :add, j.planChange = :change, j.planDestroy = :destroy where j.id = :id")
    int updatePlanSummary(@Param("id") int id,
                          @Param("add") int add,
                          @Param("change") int change,
                          @Param("destroy") int destroy);

    /** Records whether a run was a drift check and what it found, without writing back the rest of the run. */
    @Transactional
    @Modifying
    @Query("update job j set j.driftResult = :result where j.id = :id")
    int updateDriftResult(@Param("id") int id,
                          @Param("result") String result);

    /**
     * Atomically marks {@code driftResult} only when it has not been recorded yet, ensuring a failed drift check
     * cannot be counted more than once across hooks, execution, and reconciliation retries.
     */
    @Transactional
    @Modifying
    @Query("update job j set j.driftResult = :result where j.id = :id and j.driftResult is null")
    int markDriftResultIfUnset(@Param("id") int id,
                               @Param("result") String result);

    // Status sets for JPQL FIFO dispatch-ordering queries below, matching the lists
    // ScheduleJob.runExecution uses in Java.
    String ACTIVE_JOB_STATUSES = "io.terrakube.api.rs.job.JobStatus.pending, io.terrakube.api.rs.job.JobStatus.approved";
    // A plan request has not entered execution. A template approval (or a plan already
    // approved but not yet picked up by Quartz) still serializes the workspace.
    String WAITING = "io.terrakube.api.rs.job.JobStatus.waitingApproval";
    String HOLDS_PLACE = "(j.status <> " + WAITING + " OR j.planApprovalPending = false)";
    String BLOCKER_HOLDS_PLACE = "(blocker.status <> " + WAITING + " OR blocker.planApprovalPending = false)";
    String EARLIER_HOLDS_PLACE = "(earlier.status <> " + WAITING + " OR earlier.planApprovalPending = false)";
    String PREV_HOLDS_PLACE = "(prev.status <> " + WAITING + " OR prev.planApprovalPending = false)";
    String TERMINAL_JOB_STATUSES = "io.terrakube.api.rs.job.JobStatus.failed, io.terrakube.api.rs.job.JobStatus.completed, io.terrakube.api.rs.job.JobStatus.rejected, io.terrakube.api.rs.job.JobStatus.cancelled, io.terrakube.api.rs.job.JobStatus.noChanges";

    // A job in a locked workspace cannot be dispatched (ScheduleJob.doRunExecution returns early), so
    // it must not hold a place in the global FIFO queue: it would otherwise block every later job
    // in every other workspace until someone unlocks it. The one exception mirrors
    // ScheduleJob.isOwnPrApplyLock: an auto-apply job whose workspace was locked by its own PR
    // "apply" comment (WebhookService.buildPrApplyLockDescription) is still allowed to run.
    String EARLIER_NOT_LOCKED_OUT = "( earlier.workspace.locked = false" +
            " OR ( earlier.autoApply = true AND earlier.prNumber IS NOT NULL" +
            "      AND earlier.workspace.lockDescription = CONCAT('Locked by PR #', CAST(earlier.prNumber AS string), ' apply') ) )";
    String JOB_NOT_LOCKED_OUT = "( j.workspace.locked = false" +
            " OR ( j.autoApply = true AND j.prNumber IS NOT NULL" +
            "      AND j.workspace.lockDescription = CONCAT('Locked by PR #', CAST(j.prNumber AS string), ' apply') ) )";

    // The executor a job is sent to, as a string key, for the per-target FIFO admission below
    // (TK-49). It mirrors PersistentExecutorService.getExecutorUrl: the workspace's effective agent
    // (ExecutionSettings.agent - its own agent, else its project's default agent unless the project
    // inherits too, else its organization's default agent) is 'agent:<id>'. Without an agent the job
    // goes to the organization's TERRAKUBE_DEFAULT_EXECUTOR ('org:<id>') when that global variable
    // is set, else to the cluster's default executor ('default'). Two agents or organizations
    // configured with the same URL count as different targets, so they may only lose a little
    // ordering between them, never block each other.
    //
    // Each expression reads the columns of a job and of its joined workspace, project and
    // organization (TARGET_JOINS_* below, LEFT JOINs so a missing project or an organization hidden
    // by its @SQLRestriction cannot drop the row), so a query computes every job's target in the
    // same pass that reads the job instead of in a correlated subquery per pair of jobs.
    String TARGET_JOINS_J = " JOIN j.workspace jw LEFT JOIN jw.project jp LEFT JOIN jw.organization jo";
    String TARGET_JOINS_EARLIER = " JOIN earlier.workspace ew LEFT JOIN ew.project ep LEFT JOIN ew.organization eo";
    String AGENT_J = "( CASE WHEN jw.inheritAgent = false THEN jw.agent.id" +
            " WHEN jp.id IS NOT NULL AND jp.inheritAgent = false THEN jp.defaultAgent.id ELSE jo.defaultAgent.id END )";
    String AGENT_EARLIER = "( CASE WHEN ew.inheritAgent = false THEN ew.agent.id" +
            " WHEN ep.id IS NOT NULL AND ep.inheritAgent = false THEN ep.defaultAgent.id ELSE eo.defaultAgent.id END )";
    String AGENT_CANDIDATE = "( CASE WHEN cw.inheritAgent = false THEN cw.agent.id" +
            " WHEN cp.id IS NOT NULL AND cp.inheritAgent = false THEN cp.defaultAgent.id ELSE co.defaultAgent.id END )";
    // Pieces of the three target expressions below, which differ only in their aliases.
    String THEN_AGENT_KEY = " IS NOT NULL THEN CONCAT('agent:', CAST(";
    String AS_STRING = " AS string))";
    String IS_DEFAULT_EXECUTOR_THEN_ORG_KEY = ".key = 'TERRAKUBE_DEFAULT_EXECUTOR') THEN CONCAT('org:', CAST(";
    String AS_STRING_ELSE_DEFAULT_KEY = " AS string)) ELSE 'default' END";
    String JOB_TARGET = "( CASE WHEN " + AGENT_J + THEN_AGENT_KEY + AGENT_J + AS_STRING +
            " WHEN EXISTS (SELECT 1 FROM globalvar jgv WHERE jgv.organization = j.organization AND jgv" +
            IS_DEFAULT_EXECUTOR_THEN_ORG_KEY + "j.organization.id" + AS_STRING_ELSE_DEFAULT_KEY + " )";
    String EARLIER_TARGET = "( CASE WHEN " + AGENT_EARLIER + THEN_AGENT_KEY + AGENT_EARLIER + AS_STRING +
            " WHEN EXISTS (SELECT 1 FROM globalvar egv WHERE egv.organization = earlier.organization AND egv" +
            IS_DEFAULT_EXECUTOR_THEN_ORG_KEY + "earlier.organization.id" + AS_STRING_ELSE_DEFAULT_KEY + " )";
    // A scalar subquery that does not depend on the outer row, so the database evaluates it once
    // per admission check. It is null when the candidate job or its workspace is gone.
    String CANDIDATE_TARGET = "(SELECT CASE WHEN " + AGENT_CANDIDATE + THEN_AGENT_KEY + AGENT_CANDIDATE + AS_STRING +
            " WHEN EXISTS (SELECT 1 FROM globalvar cgv WHERE cgv.organization = cand.organization AND cgv" +
            IS_DEFAULT_EXECUTOR_THEN_ORG_KEY + "cand.organization.id" + AS_STRING_ELSE_DEFAULT_KEY +
            " FROM job cand JOIN cand.workspace cw LEFT JOIN cw.project cp LEFT JOIN cw.organization co" +
            " WHERE cand.id = :candidateJobId)";

    // With perTarget, an earlier job blocks the candidate only when both go to the same executor,
    // so one executor that is down or saturated no longer stalls jobs bound for another. Without it
    // the queue stays global. A candidate whose target cannot be read fails closed to the global
    // queue: every earlier job blocks it, as with the flag off.
    String EARLIER_SAME_TARGET_AS_CANDIDATE = "( :perTarget = false OR " + CANDIDATE_TARGET + " IS NULL" +
            " OR " + EARLIER_TARGET + " = " + CANDIDATE_TARGET + " )";

    /** The head of one executor's FIFO queue, and the executor target key it waits for. */
    record QueueHead(int jobId, String target) {
    }

    List<Job> findAllByOrganizationAndStatusNotInOrderByIdAsc(Organization organization, List<JobStatus> status);
    @Lock(LockModeType.PESSIMISTIC_READ)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "jakarta.persistence.query.timeout", value = "5000")})
    @Query("select j.id from job j where j.organization.id = :organizationId and j.status in :statuses"
            + " and j.workspace.inheritExecutionMode = true"
            + " and not exists (select p.id from project p where p = j.workspace.project and p.defaultExecutionMode is not null)")
    List<Integer> lockActiveInheritingOrganizationMode(@Param("organizationId") UUID organizationId,
            @Param("statuses") Collection<JobStatus> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "jakarta.persistence.query.timeout", value = "5000")})
    @Query("select j.id from job j where j.workspace.project.id = :projectId"
            + " and j.workspace.inheritExecutionMode = true and j.status in :statuses")
    List<Integer> lockActiveInheritingProjectMode(@Param("projectId") UUID projectId,
            @Param("statuses") Collection<JobStatus> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "jakarta.persistence.query.timeout", value = "5000")})
    @Query("select j.id from job j where j.organization.id = :organizationId and j.status in :statuses"
            + " and j.workspace.inheritAgent = true"
            + " and not exists (select p.id from project p where p = j.workspace.project and p.inheritAgent = false)")
    List<Integer> lockActiveInheritingOrganizationAgent(@Param("organizationId") UUID organizationId,
            @Param("statuses") Collection<JobStatus> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "jakarta.persistence.query.timeout", value = "5000")})
    @Query("select j.id from job j where j.workspace.project.id = :projectId"
            + " and j.workspace.inheritAgent = true and j.status in :statuses")
    List<Integer> lockActiveInheritingProjectAgent(@Param("projectId") UUID projectId,
            @Param("statuses") Collection<JobStatus> statuses, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "jakarta.persistence.query.timeout", value = "5000"),
            @QueryHint(name = "org.hibernate.flushMode", value = "COMMIT")})
    @Query("select j.id from job j where j.workspace.id = :workspaceId and j.status in :statuses")
    List<Integer> lockActiveForWorkspace(@Param("workspaceId") UUID workspaceId,
            @Param("statuses") Collection<JobStatus> statuses, Pageable pageable);
    List<Job> findAllByStatusInOrderByIdAsc(List<JobStatus> status);
    List<Job> findAllByOrganizationNameAndStatusInOrderByIdAsc(String organizationName, List<JobStatus> status);

    @Query("SELECT count(j) FROM job j WHERE j.via = :via AND j.status IN :statuses")
    long countByViaAndStatusIn(@Param("via") String via, @Param("statuses") List<JobStatus> statuses);


    Optional<List<Job>> findAllByWorkspaceAndStatusNotInOrderByIdAsc(Workspace workspace, List<JobStatus> status);
    List<Job> findAllByWorkspaceAndStatusInOrderByIdDesc(Workspace workspace, List<JobStatus> jobStatuses);
    @Query("select j from job j where j.workspace = :workspace and j.id < :jobId "
            + "and j.status not in :statuses and " + HOLDS_PLACE)
    Optional<List<Job>> findByWorkspaceAndStatusNotInAndIdLessThan(@Param("workspace") Workspace workspace,
            @Param("statuses") List<JobStatus> jobStatuses, @Param("jobId") int jobId);

    @Query("select count(j) from job j where j.workspace = :workspace and j.id <> :jobId "
            + "and (:allJobs = true or j.id > :jobId) and j.status in :statuses and " + HOLDS_PLACE)
    long countConflictingRuns(@Param("workspace") Workspace workspace, @Param("jobId") int jobId,
            @Param("allJobs") boolean allJobs, @Param("statuses") Collection<JobStatus> statuses);
    Optional<List<Job>> findByWorkspaceAndStatusInAndIdLessThanOrderByIdDesc(Workspace workspace, List<JobStatus> jobStatuses, int jobId);

    Optional<List<Job>> findByWorkspaceAndStatusInAndIdLessThan(Workspace workspace, List<JobStatus> jobStatuses, int jobId);

    Optional<Job> findFirstByWorkspaceAndStatusAndPolicyEvaluationOnlyFalseOrderByIdDesc(
            Workspace workspace, JobStatus status);

    Optional<Job> findFirstByWorkspaceAndStatusInOrderByIdDesc(Workspace workspace, List<JobStatus> jobStatuses);
    Optional<Job> findFirstByWorkspaceAndStatusInOrderByIdAsc(Workspace workspace, List<JobStatus> jobStatuses);
    Optional<Job> findFirstByWorkspaceAndIdNotAndStatusInOrderByIdAsc(Workspace workspace, int jobId, Collection<JobStatus> jobStatuses);
    Optional<Job> findFirstByWorkspaceOrderByIdDesc(Workspace workspace);
    // The run before this one that changed last: when it changed is when the workspace queue let this one start.
    Optional<Job> findFirstByWorkspaceAndIdLessThanOrderByUpdatedDateDesc(Workspace workspace, int jobId);

    /**
     * Finds the most recent other job on the same PR with a posted plan comment, so replans can
     * update that comment in place instead of posting a new one. Apply jobs (autoApply=true) are
     * excluded so an apply's audit-trail comment is never overwritten by a later plan.
     */
    Optional<Job> findFirstByWorkspaceAndPrNumberAndIdNotAndAutoApplyFalseAndPrCommentIdIsNotNullOrderByIdDesc(
            Workspace workspace, Integer prNumber, int id);

    boolean existsByWorkspaceAndPrNumberAndIdGreaterThanAndCommitIdNot(
            Workspace workspace, Integer prNumber, int id, String commitId);

    boolean existsByWorkspaceAndPrNumberAndIdGreaterThanAndPrCommentId(
            Workspace workspace, Integer prNumber, int id, String prCommentId);

    // Only the PR comment columns, so a service that holds an old copy of the job cannot write the rest of
    // it back, and a job that was pruned meanwhile is not written again (0 rows, not a new row).
    @Transactional
    @Modifying(flushAutomatically = true)
    @Query("update job j set j.prCommentId = :commentId, j.prCommentError = :error where j.id = :jobId")
    int updatePrComment(@Param("jobId") int jobId, @Param("commentId") String commentId, @Param("error") String error);

    @Transactional
    @Modifying(flushAutomatically = true)
    @Query("update job j set j.prCommentInterim = :interim where j.id = :jobId")
    int updatePrCommentInterim(@Param("jobId") int jobId, @Param("interim") boolean interim);

    // Bulk update on purpose: the plan artifacts are already deleted when this runs, after the job's
    // own update has committed, so it must not trigger the job's hooks again.
    @Transactional
    @Modifying(flushAutomatically = true)
    @Query("update job j set j.terraformPlanArtifacts = null, j.terraformPlanArtifactsChecksum = null where j.id = :jobId")
    int clearPlanArtifactsLocation(@Param("jobId") int jobId);

    @Modifying(flushAutomatically = true)
    @Query("update job j set j.status = :status where j.id = :jobId")
    int updateStatusById(@Param("status") JobStatus status, @Param("jobId") int jobId);

    @Modifying(flushAutomatically = true)
    @Query("update job j set j.status = :newStatus where j.id = :jobId and j.status in :currentStatuses")
    int updateStatusByIdAndStatusIn(@Param("newStatus") JobStatus newStatus, @Param("jobId") int jobId, @Param("currentStatuses") List<JobStatus> currentStatuses);

    // A waiting Git review leaves drift evaluation eligible, but don't enqueue a duplicate
    // evaluation if the existing evaluation itself still needs approval.
    @Query("select j.id from job j where j.workspace.id = :workspaceId and j.status not in ("
            + TERMINAL_JOB_STATUSES + ") and (" + HOLDS_PLACE + " or j.policyEvaluationOnly = true)")
    List<Integer> findPolicyDriftBlockers(@Param("workspaceId") UUID workspaceId);

    // Cancel only if the same revision still needs review.
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update job j set j.status = io.terrakube.api.rs.job.JobStatus.cancelled, "
            + "j.output = :reason, j.updatedDate = :now where j.id = :id and j.commitId = :sha "
            + "and j.planApprovalPending = true and j.status = " + WAITING)
    int cancelStalePlanRequest(@Param("id") int id, @Param("sha") String sha,
            @Param("reason") String reason, @Param("now") Date now);

    // Records that the scheduler handed the step to an executor, only while the job is still pending/approved
    // and the step itself is still pending, in one statement: a job cancelled while being dispatched stays
    // cancelled, a job already running stays running, and a step that already finished and returned the job
    // to pending for a later step cannot be regressed back to queue.
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update job j set j.status = io.terrakube.api.rs.job.JobStatus.queue, j.dispatchNextRetryAt = null, "
            + "j.dispatchFailureCount = case when j.planApprovedCommit is null then j.dispatchFailureCount else 0 end, "
            + "j.dispatchFirstFailureAt = case when j.planApprovedCommit is null then j.dispatchFirstFailureAt else null end, "
            + "j.dispatchLastError = null, j.updatedDate = :now where j.id = :jobId "
            + "and j.status in (io.terrakube.api.rs.job.JobStatus.pending, io.terrakube.api.rs.job.JobStatus.approved) "
            + "and exists (select 1 from step s where s.id = :stepId and s.job.id = :jobId and s.status = io.terrakube.api.rs.job.JobStatus.pending)")
    int markDispatched(@Param("jobId") int jobId, @Param("stepId") UUID stepId, @Param("now") Date now);

    // Fails a job on a terminal dispatch error only while the job is still pending/approved and the target
    // step is still pending, without overwriting output/plan columns or clobbering a concurrent execution.
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update job j set j.status = io.terrakube.api.rs.job.JobStatus.failed, j.updatedDate = :now where j.id = :jobId "
            + "and j.status in (io.terrakube.api.rs.job.JobStatus.pending, io.terrakube.api.rs.job.JobStatus.approved) "
            + "and exists (select 1 from step s where s.id = :stepId and s.job.id = :jobId and s.status = io.terrakube.api.rs.job.JobStatus.pending)")
    int failDispatched(@Param("jobId") int jobId, @Param("stepId") UUID stepId, @Param("now") Date now);

    /**
     * Pins the version a job resolved from its constraint: only when none is set yet, or it is the same one,
     * only while the job is still active, in one statement, so two writers cannot both win. Returns 1 when
     * the job now has that version.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update job j set j.resolvedTerraformVersion = :version "
            + "where j.id = :jobId and j.organization.id = :organizationId "
            + "and j.status in (io.terrakube.api.rs.job.JobStatus.pending, io.terrakube.api.rs.job.JobStatus.waitingApproval, "
            + "io.terrakube.api.rs.job.JobStatus.approved, io.terrakube.api.rs.job.JobStatus.queue, "
            + "io.terrakube.api.rs.job.JobStatus.running) "
            + "and (j.resolvedTerraformVersion is null or j.resolvedTerraformVersion = :version)")
    int pinResolvedTerraformVersion(@Param("jobId") int jobId, @Param("organizationId") UUID organizationId,
                                    @Param("version") String version);

    @Query(value = "SELECT id FROM job WHERE workspace_id = :workspaceId", nativeQuery = true)
    List<Integer> findAllJobIdsByWorkspaceIncludingDeleted(@Param("workspaceId") String workspaceId);

    @Query(value = "SELECT id FROM job WHERE workspace_id = :workspaceId AND status NOT IN ('failed','completed','rejected','cancelled','noChanges','notExecuted')", nativeQuery = true)
    List<Integer> findActiveJobIdsByWorkspace(@Param("workspaceId") String workspaceId);

    /**
     * Ids of jobs that reached a terminal status inside the trailing sweep window - used to reclaim
     * their live-log Redis streams. Native so soft-deleted jobs are included.
     */
    @Query(value = "SELECT id FROM job WHERE status IN " +
            "('completed','failed','cancelled','rejected','noChanges','notExecuted') " +
            "AND updated_date >= :from AND updated_date < :cutoff", nativeQuery = true)
    List<Integer> findTerminalJobIdsUpdatedBetween(@Param("from") java.util.Date from,
                                                   @Param("cutoff") java.util.Date cutoff);

    /**
     * The run trigger fan-out idempotency key: at most one dependent job per (destination
     * workspace, upstream job) pair. {@code RunTriggerDispatchService.enqueue} checks this
     * before persisting a new dependent so a reclaimed or retried {@code RunTriggerEvent} does
     * not create a duplicate job and a duplicate Quartz schedule. {@code OrderByIdDesc} is
     * defensive only - it picks the most recent if rows written before this check existed ever
     * produced more than one.
     */
    Optional<Job> findFirstByWorkspaceAndTriggeredByJobIdOrderByIdDesc(Workspace workspace, Integer triggeredByJobId);

    /**
     * Row-locks the job for the rest of the caller's transaction. Two overlapping Quartz
     * firings for the same job (the ad-hoc trigger fired by ScheduleJobService.createJobContext
     * racing the first tick of its own 30s recurring trigger, or a createJobContextNow one-shot
     * racing an in-flight run - see the concurrency note on ScheduleJob) can otherwise both reach
     * TclService.initJobConfiguration before either has committed its step inserts, so both
     * observe "no steps yet" and both create the template's steps - each duplicate is later
     * dispatched and genuinely executed on its own scheduling cycle. Taking this lock first
     * forces a second overlapping transaction to block until the first commits, so it then sees
     * the already-created steps and skips creating its own.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from job j where j.id = :jobId")
    Job lockForUpdate(@Param("jobId") int jobId);

    /**
     * True if no earlier pending/approved job exists with a smaller id - i.e. candidateJobId is
     * the oldest job currently eligible for the shared executor pool. Does not re-check
     * candidateJobId's own per-workspace blocking; ScheduleJob already does that before calling
     * this.
     */
    @Query("SELECT CASE WHEN NOT EXISTS (" +
            "  SELECT 1 FROM job earlier" + TARGET_JOINS_EARLIER +
            "  WHERE earlier.id < :candidateJobId" +
            "    AND earlier.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "    AND earlier.deleted = false" +
            "    AND earlier.workspace.deleted = false" +
            "    AND " + EARLIER_NOT_LOCKED_OUT +
            "    AND " + EARLIER_SAME_TARGET_AS_CANDIDATE +
            "    AND NOT EXISTS (" +
            "      SELECT 1 FROM job blocker" +
            "      WHERE blocker.workspace = earlier.workspace" +
            "        AND blocker.id < earlier.id" +
            "        AND blocker.deleted = false" +
            "        AND blocker.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "        AND " + BLOCKER_HOLDS_PLACE +
            "    )" +
            ") THEN true ELSE false END")
    boolean isJobNextInDispatchOrder(@Param("candidateJobId") int candidateJobId, @Param("perTarget") boolean perTarget);

    /** {@link #isJobNextInDispatchOrder(int, boolean)} with one global queue across every executor. */
    default boolean isJobNextInDispatchOrder(int candidateJobId) {
        return isJobNextInDispatchOrder(candidateJobId, false);
    }

    /**
     * The oldest pending/approved, workspace-unblocked job id waiting for the shared executor
     * pool, or null if none. Used to wake the next job immediately instead of waiting up to 30s.
     */
    @Query("SELECT MIN(j.id) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND NOT EXISTS (" +
            "     SELECT 1 FROM job earlier" +
            "     WHERE earlier.workspace = j.workspace" +
            "       AND earlier.id < j.id" +
            "       AND earlier.deleted = false" +
            "       AND earlier.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + EARLIER_HOLDS_PLACE +
            "   )")
    Integer findNextDispatchableJobId();

    /** Pending/approved jobs with an executable step that are held out of the FIFO queue only because
     *  their workspace is locked (ScheduleJob will not dispatch them until it is unlocked). Visibility
     *  gauge for #3728. */
    @Query("SELECT COUNT(j) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND NOT " + JOB_NOT_LOCKED_OUT +
            "   AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "         OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )")
    int countJobsHeldByLockedWorkspace();

    // --- Guarded variants (design doc 2026-09-02 §3.6) --------------------------------------
    // An earlier pending/approved job only blocks the FIFO queue when it still has an executable
    // step: it has no steps yet (not initialised) OR at least one step is still pending. A job
    // with steps but none pending has consumed all its work and must not block later jobs.
    // queue/running/waitingApproval blockers are untouched - the executor or a user owns those,
    // and a step can legitimately be 'running' with zero pending steps mid-apply.

    /** Guarded variant of {@link #isJobNextInDispatchOrder}. */
    @Query("SELECT CASE WHEN NOT EXISTS (" +
            "  SELECT 1 FROM job earlier" + TARGET_JOINS_EARLIER +
            "  WHERE earlier.id < :candidateJobId" +
            "    AND earlier.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "    AND earlier.deleted = false" +
            "    AND earlier.workspace.deleted = false" +
            "    AND " + EARLIER_NOT_LOCKED_OUT +
            "    AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = earlier)" +
            "          OR EXISTS (SELECT 1 FROM step s WHERE s.job = earlier AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "    AND " + EARLIER_SAME_TARGET_AS_CANDIDATE +
            "    AND NOT EXISTS (" +
            "      SELECT 1 FROM job blocker" +
            "      WHERE blocker.workspace = earlier.workspace" +
            "        AND blocker.id < earlier.id" +
            "        AND blocker.deleted = false" +
            "        AND blocker.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "        AND " + BLOCKER_HOLDS_PLACE +
            "    )" +
            ") THEN true ELSE false END")
    boolean isJobNextInDispatchOrderExecutable(@Param("candidateJobId") int candidateJobId, @Param("perTarget") boolean perTarget);

    /** {@link #isJobNextInDispatchOrderExecutable(int, boolean)} with one global queue across every executor. */
    default boolean isJobNextInDispatchOrderExecutable(int candidateJobId) {
        return isJobNextInDispatchOrderExecutable(candidateJobId, false);
    }

    /** Guarded variant of {@link #findNextDispatchableJobId}. */
    @Query("SELECT MIN(j.id) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "         OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   AND NOT EXISTS (" +
            "     SELECT 1 FROM job earlier" +
            "     WHERE earlier.workspace = j.workspace" +
            "       AND earlier.id < j.id" +
            "       AND earlier.deleted = false" +
            "       AND earlier.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + EARLIER_HOLDS_PLACE +
            "       AND ( earlier.status NOT IN (" + ACTIVE_JOB_STATUSES + ")" +
            "             OR NOT EXISTS (SELECT 1 FROM step s2 WHERE s2.job = earlier)" +
            "             OR EXISTS (SELECT 1 FROM step s2 WHERE s2.job = earlier AND s2.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   )")
    Integer findNextDispatchableExecutableJobId();

    /** Count of jobs the guarded FIFO-admission query currently considers eligible - a
     *  pending/approved job that is uninitialised or still has a pending step. Queue-depth gauge. */
    @Query("SELECT COUNT(j) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "         OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )")
    int countDispatchEligibleJobs();

    // --- Dispatch-retry-aware variants (issues #3665/#3666) --------------------------------
    // Layered on top of the guarded (step-aware) variants above, not a modification of them, so
    // admissionGuardEnabled and dispatch-retry's admissionDeferralEnabled stay two independently
    // selectable rollout phases. A job currently deferred by the bounded dispatch-retry backoff
    // (dispatchNextRetryAt in the future) is excluded from the *global, cross-workspace* "earlier
    // blocker" set - but only when earlier is in a *different* workspace from the candidate. When
    // earlier shares the candidate's own workspace, the backoff predicate is skipped (earlier
    // still counts as blocking) so same-workspace ordering survives regardless of backoff state -
    // exactly the same invariant the inner per-workspace "blocker" subquery already protects for
    // the zero-pending-step guard.

    /** Guarded + dispatch-retry-aware variant of {@link #isJobNextInDispatchOrder}. */
    @Query("SELECT CASE WHEN NOT EXISTS (" +
            "  SELECT 1 FROM job earlier" + TARGET_JOINS_EARLIER +
            "  WHERE earlier.id < :candidateJobId" +
            "    AND earlier.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "    AND earlier.deleted = false" +
            "    AND earlier.workspace.deleted = false" +
            "    AND " + EARLIER_NOT_LOCKED_OUT +
            "    AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = earlier)" +
            "          OR EXISTS (SELECT 1 FROM step s WHERE s.job = earlier AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "    AND ( earlier.workspace = (SELECT c.workspace FROM job c WHERE c.id = :candidateJobId)" +
            "          OR earlier.dispatchNextRetryAt IS NULL OR earlier.dispatchNextRetryAt <= CURRENT_TIMESTAMP )" +
            "    AND " + EARLIER_SAME_TARGET_AS_CANDIDATE +
            "    AND NOT EXISTS (" +
            "      SELECT 1 FROM job blocker" +
            "      WHERE blocker.workspace = earlier.workspace" +
            "        AND blocker.id < earlier.id" +
            "        AND blocker.deleted = false" +
            "        AND blocker.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "        AND " + BLOCKER_HOLDS_PLACE +
            "    )" +
            ") THEN true ELSE false END")
    boolean isJobNextInDispatchOrderExecutableNotDeferred(@Param("candidateJobId") int candidateJobId, @Param("perTarget") boolean perTarget);

    /** {@link #isJobNextInDispatchOrderExecutableNotDeferred(int, boolean)} with one global queue across every executor. */
    default boolean isJobNextInDispatchOrderExecutableNotDeferred(int candidateJobId) {
        return isJobNextInDispatchOrderExecutableNotDeferred(candidateJobId, false);
    }

    /** Guarded + dispatch-retry-aware variant of {@link #findNextDispatchableJobId}. */
    @Query("SELECT MIN(j.id) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "         OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   AND ( j.dispatchNextRetryAt IS NULL OR j.dispatchNextRetryAt <= CURRENT_TIMESTAMP )" +
            "   AND NOT EXISTS (" +
            "     SELECT 1 FROM job earlier" +
            "     WHERE earlier.workspace = j.workspace" +
            "       AND earlier.id < j.id" +
            "       AND earlier.deleted = false" +
            "       AND earlier.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + EARLIER_HOLDS_PLACE +
            "       AND ( earlier.status NOT IN (" + ACTIVE_JOB_STATUSES + ")" +
            "             OR NOT EXISTS (SELECT 1 FROM step s2 WHERE s2.job = earlier)" +
            "             OR EXISTS (SELECT 1 FROM step s2 WHERE s2.job = earlier AND s2.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   )")
    Integer findNextDispatchableExecutableNotDeferredJobId();

    /** Count for the "dispatch-deferred" gauge: the subset of {@link #countDispatchEligibleJobs}
     *  that is additionally excluded purely by dispatch-retry backoff. */
    @Query("SELECT COUNT(j) FROM job j" +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND j.workspace.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "         OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   AND ( j.dispatchNextRetryAt IS NULL OR j.dispatchNextRetryAt <= CURRENT_TIMESTAMP )")
    int countDispatchEligibleNotDeferredJobs();

    // --- Per-target queue heads (TK-49) ----------------------------------------------------
    // With per-target FIFO each executor has its own queue. Its head is what the matching
    // isJobNextInDispatchOrder* check admits: a dispatchable job (same eligibility as the matching
    // findNextDispatchable*JobId) with no earlier job bound for the same executor that holds a
    // place in the queue.
    //
    // The jobs that hold a place (the "earlier" side of the admission check) are a subset of the
    // dispatchable ones, so the head of each queue is the oldest job holding a place in it, found
    // with one GROUP BY over the target computed per job (linear in the backlog, where comparing the
    // target of every pair of jobs was quadratic). The guarded variants add the rare dispatchable
    // job that holds no place because an earlier job of its workspace is still open but has nothing
    // left to run; it is a head too when it is older than the head of its queue.

    String PLACE_HOLDER_FROM = " FROM job j" + TARGET_JOINS_J +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND jw.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND NOT EXISTS (" +
            "     SELECT 1 FROM job blocker" +
            "     WHERE blocker.workspace = j.workspace" +
            "       AND blocker.id < j.id" +
            "       AND blocker.deleted = false" +
            "       AND blocker.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + BLOCKER_HOLDS_PLACE +
            "   )";
    String JOB_EXECUTABLE = " ( NOT EXISTS (SELECT 1 FROM step s WHERE s.job = j)" +
            "   OR EXISTS (SELECT 1 FROM step s WHERE s.job = j AND s.status = io.terrakube.api.rs.job.JobStatus.pending) )";
    String JOB_NOT_DEFERRED = " ( j.dispatchNextRetryAt IS NULL OR j.dispatchNextRetryAt <= CURRENT_TIMESTAMP )";
    // Dispatchable (as in findNextDispatchableExecutable*JobId) without holding a place: an earlier
    // open job of the same workspace exists, but every one of them is pending/approved with no step
    // left to run.
    String EXECUTABLE_WITHOUT_PLACE_FROM = " FROM job j" + TARGET_JOINS_J +
            " WHERE j.status IN (" + ACTIVE_JOB_STATUSES + ")" +
            "   AND j.deleted = false" +
            "   AND jw.deleted = false" +
            "   AND " + JOB_NOT_LOCKED_OUT +
            "   AND " + JOB_EXECUTABLE +
            "   AND EXISTS (" +
            "     SELECT 1 FROM job prev" +
            "     WHERE prev.workspace = j.workspace" +
            "       AND prev.id < j.id" +
            "       AND prev.deleted = false" +
            "       AND prev.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + PREV_HOLDS_PLACE +
            "   )" +
            "   AND NOT EXISTS (" +
            "     SELECT 1 FROM job prev" +
            "     WHERE prev.workspace = j.workspace" +
            "       AND prev.id < j.id" +
            "       AND prev.deleted = false" +
            "       AND prev.status NOT IN (" + TERMINAL_JOB_STATUSES + ")" +
            "       AND " + PREV_HOLDS_PLACE +
            "       AND ( prev.status NOT IN (" + ACTIVE_JOB_STATUSES + ")" +
            "             OR NOT EXISTS (SELECT 1 FROM step s2 WHERE s2.job = prev)" +
            "             OR EXISTS (SELECT 1 FROM step s2 WHERE s2.job = prev AND s2.status = io.terrakube.api.rs.job.JobStatus.pending) )" +
            "   )";

    /** Oldest place-holding job per executor target, as rows of (target, job id). */
    @Query("SELECT q.target, MIN(q.id) FROM (SELECT j.id AS id, " + JOB_TARGET + " AS target" +
            PLACE_HOLDER_FROM + ") AS q GROUP BY q.target")
    List<Object[]> findQueueHeadRowsPerTarget();

    /** {@link #findQueueHeadRowsPerTarget()} counting only jobs with a step left to run. */
    @Query("SELECT q.target, MIN(q.id) FROM (SELECT j.id AS id, " + JOB_TARGET + " AS target" +
            PLACE_HOLDER_FROM + " AND " + JOB_EXECUTABLE + ") AS q GROUP BY q.target")
    List<Object[]> findQueueHeadRowsPerTargetExecutable();

    /** {@link #findQueueHeadRowsPerTargetExecutable()} without the jobs in dispatch-retry backoff. */
    @Query("SELECT q.target, MIN(q.id) FROM (SELECT j.id AS id, " + JOB_TARGET + " AS target" +
            PLACE_HOLDER_FROM + " AND " + JOB_EXECUTABLE + " AND " + JOB_NOT_DEFERRED + ") AS q GROUP BY q.target")
    List<Object[]> findQueueHeadRowsPerTargetExecutableNotDeferred();

    /** Dispatchable jobs that hold no place in their queue, as rows of (target, job id). */
    @Query("SELECT " + JOB_TARGET + ", j.id" + EXECUTABLE_WITHOUT_PLACE_FROM)
    List<Object[]> findExecutableWithoutPlaceRows();

    /** {@link #findExecutableWithoutPlaceRows()} without the jobs in dispatch-retry backoff. */
    @Query("SELECT " + JOB_TARGET + ", j.id" + EXECUTABLE_WITHOUT_PLACE_FROM + " AND " + JOB_NOT_DEFERRED)
    List<Object[]> findExecutableNotDeferredWithoutPlaceRows();

    /**
     * The heads of every executor queue, oldest first: per target, the jobs the matching
     * isJobNextInDispatchOrder* check would admit. Usually one job per executor that has work waiting.
     *
     * @param admissionGuard only jobs with a step left to run hold a place (the *Executable* variants)
     * @param deferralGuard  jobs in dispatch-retry backoff do not either (the *NotDeferred variants); implies admissionGuard
     */
    default List<QueueHead> findPerTargetQueueHeads(boolean admissionGuard, boolean deferralGuard) {
        if (deferralGuard) {
            return QueueHeads.merge(findQueueHeadRowsPerTargetExecutableNotDeferred(), findExecutableNotDeferredWithoutPlaceRows());
        }
        if (admissionGuard) {
            return QueueHeads.merge(findQueueHeadRowsPerTargetExecutable(), findExecutableWithoutPlaceRows());
        }
        // Unguarded, a job is dispatchable exactly when it holds a place.
        return QueueHeads.merge(findQueueHeadRowsPerTarget(), List.of());
    }

    /** Per-target counterpart of {@link #findNextDispatchableJobId}: the head job ids, oldest first. */
    default List<Integer> findPerTargetQueueHeadJobIds() {
        return QueueHeads.jobIds(findPerTargetQueueHeads(false, false));
    }

    /** Per-target counterpart of {@link #findNextDispatchableExecutableJobId}. */
    default List<Integer> findPerTargetQueueHeadExecutableJobIds() {
        return QueueHeads.jobIds(findPerTargetQueueHeads(true, false));
    }

    /** Per-target counterpart of {@link #findNextDispatchableExecutableNotDeferredJobId}. */
    default List<Integer> findPerTargetQueueHeadExecutableNotDeferredJobIds() {
        return QueueHeads.jobIds(findPerTargetQueueHeads(true, true));
    }

    /** The executor target of each of these jobs, as rows of (job id, target); jobs whose workspace is gone have none. */
    @Query("SELECT j.id, " + JOB_TARGET + " FROM job j" + TARGET_JOINS_J + " WHERE j.id IN :jobIds")
    List<Object[]> findExecutorTargetRows(@Param("jobIds") Collection<Integer> jobIds);

    /** Ids bound per IN list: SQL Server takes at most 2100 parameters in one statement. */
    int ID_BATCH = 1000;

    /** The executor target key of each of these jobs, by job id; see {@link #JOB_TARGET}. */
    default Map<Integer, String> findExecutorTargets(Collection<Integer> jobIds) {
        List<Integer> ids = List.copyOf(jobIds);
        Map<Integer, String> targets = new HashMap<>();
        for (int from = 0; from < ids.size(); from += ID_BATCH) {
            for (Object[] row : findExecutorTargetRows(ids.subList(from, Math.min(ids.size(), from + ID_BATCH)))) {
                targets.put(((Number) row[0]).intValue(), (String) row[1]);
            }
        }
        return targets;
    }

    /** (job id, created date) of these jobs, for the queue head age gauges. */
    @Query("SELECT j.id, j.createdDate FROM job j WHERE j.id IN :jobIds")
    List<Object[]> findCreatedDateRows(@Param("jobIds") Collection<Integer> jobIds);

    /** When each of these jobs was created, by job id; jobs without a created date are left out. */
    default Map<Integer, Instant> findCreatedAt(Collection<Integer> jobIds) {
        Map<Integer, Instant> created = new HashMap<>();
        for (Object[] row : findCreatedDateRows(jobIds)) {
            if (row[1] instanceof Date date) {
                created.put(((Number) row[0]).intValue(), date.toInstant());
            }
        }
        return created;
    }

    /** The executor target key of this job, empty when the job or its workspace is gone. */
    default Optional<String> findExecutorTarget(int jobId) {
        return Optional.ofNullable(findExecutorTargets(List.of(jobId)).get(jobId));
    }
}
