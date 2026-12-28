package io.terrakube.api.repository;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.policy.PolicyComplianceStatus;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface WorkspaceRepository extends JpaRepository<Workspace, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"))
    @Query("select w.id from workspace w where w.id = :id")
    Optional<UUID> lockWorkspaceId(@Param("id") UUID id);

    @Query("select w.organization.id from workspace w where w.id = :id")
    Optional<UUID> findOrganizationId(@Param("id") UUID id);

    @Transactional
    default Optional<UUID> lockOrganizationId(UUID id) {
        // Lock the workspace itself: selecting w.organization.id with a lock targets the joined organization.
        return lockWorkspaceId(id).isEmpty() ? Optional.empty() : findOrganizationId(id);
    }

    /**
     * Counts the workspaces a person can still see in a project. Native so it is explicit about {@code deleted}. The
     * flag is compared as an integer because SQL Server has no boolean literals.
     */
    @Query(value = "select count(w.id) from workspace w where w.project_id = :projectId and cast(w.deleted as integer) = 0",
            nativeQuery = true)
    long countLiveByProject(@Param("projectId") String projectId);

    @Query(value = "select count(w.id) from workspace w where w.project_id = :projectId", nativeQuery = true)
    long countAllByProject(@Param("projectId") String projectId);

    // Include soft-deleted workspaces: their foreign keys still prevent deleting the agent.
    @Query(value = "select count(w.id) from workspace w where w.agent_id = :agentId", nativeQuery = true)
    long countAllByAgentId(@Param("agentId") String agentId);

    /**
     * Records a drift check on its own columns, so it cannot write back what a concurrent save of the entity changed,
     * and only when no newer check is recorded: a late write of an older run must not replace a newer result.
     *
     * @return 1 when recorded, 0 when a newer check is already there
     */
    @Transactional
    @Modifying
    @Query("update workspace w set w.driftStatus = :status, w.driftFirstSeen = :firstSeen, "
            + "w.driftLastChecked = :checked, w.driftJobId = :jobId, "
            + "w.driftAdd = :driftAdd, w.driftChange = :driftChange, w.driftDestroy = :driftDestroy, "
            + "w.driftConsecutiveFailures = 0, w.driftAutoPaused = false where w.id = :id "
            + "and (w.driftJobId is null or w.driftJobId <= :jobId)")
    int updateDrift(@Param("id") UUID id, @Param("status") String status, @Param("firstSeen") Date firstSeen,
                    @Param("checked") Date checked, @Param("jobId") Integer jobId,
                    @Param("driftAdd") Integer driftAdd, @Param("driftChange") Integer driftChange,
                    @Param("driftDestroy") Integer driftDestroy);

    /**
     * Backfills exact drift resource counts arrived late via spool recovery without altering newer failure
     * counters, auto-pause state, or {@code driftFirstSeen}.
     */
    @Transactional
    @Modifying
    @Query("update workspace w set w.driftAdd = :driftAdd, w.driftChange = :driftChange, "
            + "w.driftDestroy = :driftDestroy where w.id = :id and w.driftJobId = :jobId and w.driftAdd is null")
    int backfillDriftCounts(@Param("id") UUID id, @Param("jobId") Integer jobId,
                            @Param("driftAdd") Integer driftAdd, @Param("driftChange") Integer driftChange,
                            @Param("driftDestroy") Integer driftDestroy);

    /**
     * Increments the consecutive failure counter for automated workspace drift checks and auto-pauses
     * drift detection once the failure threshold is reached, ignoring stale runs older than {@code driftJobId}.
     */
    @Transactional
    @Modifying
    @Query("update workspace w set w.driftConsecutiveFailures = w.driftConsecutiveFailures + 1, "
            + "w.driftAutoPaused = case when w.driftConsecutiveFailures + 1 >= :threshold then true else w.driftAutoPaused end "
            + "where w.id = :id and (w.driftJobId is null or w.driftJobId < :jobId)")
    int recordDriftCheckFailure(@Param("id") UUID id,
                                @Param("threshold") int autoPauseThreshold,
                                @Param("jobId") int jobId);

    /**
     * Resets consecutive drift check failures and clears auto-pause state.
     */
    @Transactional
    @Modifying
    @Query("update workspace w set w.driftConsecutiveFailures = 0, w.driftAutoPaused = false where w.id = :id")
    int resetDriftFailures(@Param("id") UUID id);

    @Query("select w from workspace w left join fetch w.organization left join fetch w.project where w.id = :id")
    Optional<Workspace> findByIdWithExecutionHierarchy(@Param("id") UUID id);

    /**
     * Returns a page of eligible workspaces opted into nightly batch drift detection ordered oldest-checked first.
     */
    @Query("select w from workspace w left join fetch w.organization o left join fetch w.project p "
            + "where w.driftDetectionEnabled = true "
            + "and w.driftScheduleMode = io.terrakube.api.rs.workspace.DriftScheduleMode.NIGHTLY_BATCH "
            + "and w.driftAutoPaused = false and w.deleted = false and w.locked = false "
            + "and (w.lastJobStatus is null or w.lastJobStatus <> io.terrakube.api.rs.job.JobStatus.NeverExecuted) "
            + "and (w.driftLastChecked is null or w.driftLastChecked < :cooldownCutoff) "
            + "and ((w.inheritExecutionMode = false and (w.executionMode is null or w.executionMode <> io.terrakube.api.rs.ExecutionMode.local)) "
            + "or (w.inheritExecutionMode = true and (p.defaultExecutionMode <> 'local' or "
            + "(p.defaultExecutionMode is null and (o.executionMode is null or o.executionMode <> io.terrakube.api.rs.ExecutionMode.local))))) "
            + "and (:lastId is null or (:lastChecked is null and (w.driftLastChecked is not null or w.id > :lastId)) "
            + "or w.driftLastChecked > :lastChecked or (w.driftLastChecked = :lastChecked and w.id > :lastId)) "
            + "and not exists (select 1 from job j where j.workspace = w and j.status not in ("
            + "io.terrakube.api.rs.job.JobStatus.failed, "
            + "io.terrakube.api.rs.job.JobStatus.completed, "
            + "io.terrakube.api.rs.job.JobStatus.rejected, "
            + "io.terrakube.api.rs.job.JobStatus.cancelled, "
            + "io.terrakube.api.rs.job.JobStatus.noChanges, "
            + "io.terrakube.api.rs.job.JobStatus.notExecuted)) "
            + "and not exists (select 1 from job latest where latest.workspace = w "
            + "and latest.id = (select max(j2.id) from job j2 where j2.workspace = w) "
            + "and (latest.via in ('WorkspaceDrift', 'WorkspaceDriftRemediate') "
            + "or latest.status in (io.terrakube.api.rs.job.JobStatus.completed, "
            + "io.terrakube.api.rs.job.JobStatus.noChanges)) "
            + "and coalesce(latest.updatedDate, latest.createdDate) >= :cooldownCutoff) "
            + "order by w.driftLastChecked asc nulls first, w.id asc")
    Page<Workspace> findEligibleNightlyDriftCandidates(
            @Param("cooldownCutoff") Date cooldownCutoff,
            @Param("lastId") UUID lastId,
            @Param("lastChecked") Date lastChecked,
            Pageable pageable);

    /** A page of the ids of the project's workspaces, without a count query. Soft deleted ones are excluded. */
    @Query("select w.id from workspace w where w.project = :project order by w.id")
    Slice<UUID> findIdsByProject(@Param("project") Project project, Pageable pageable);


    /**
     * Lets go of the soft deleted workspaces of a project. They are invisible, so they cannot be moved or deleted
     * by the person deleting the project, yet their {@code project_id} would still fail {@code fk_workspace_project}.
     */
    @Transactional
    @Modifying
    @Query(value = "update workspace set project_id = null where project_id = :projectId and cast(deleted as integer) = 1",
            nativeQuery = true)
    int detachDeletedFromProject(@Param("projectId") String projectId);


    /**
     * Returns a page of workspaces for drift-scan use; generates a paginated SELECT
     * rather than an unguarded findAll() that loads the entire table into memory.
     */
    Page<Workspace> findAll(Pageable pageable);

    /**
     * Workspaces whose last job status says a run is still active although none of their runs is.
     * That is what a status change made without Elide's hooks leaves behind (#3727): the run
     * finished or was closed, but the workspace list keeps showing "Waiting approval" or "Running".
     */
    @Query("SELECT w FROM workspace w WHERE w.deleted = false AND w.lastJobStatus IN :activeStatuses" +
            " AND NOT EXISTS (SELECT 1 FROM job j WHERE j.workspace = w AND j.status IN :activeStatuses)" +
            " ORDER BY w.id")
    List<Workspace> findWithStaleActiveJobStatus(@Param("activeStatuses") List<JobStatus> activeStatuses,
                                                 Pageable pageable);

    /**
     * Corrects the status of a workspace found by {@link #findWithStaleActiveJobStatus}, only if it is still
     * the stale one and still has no active run. A run created since then has set its own status, which this
     * must not overwrite, and only the two columns are written so nothing else of the workspace is touched.
     *
     * @return 1 when the workspace was corrected, 0 when it changed in the meantime
     */
    @Modifying
    @Query("UPDATE workspace w SET w.lastJobStatus = :newStatus, w.lastJobDate = :newDate" +
            " WHERE w.id = :id AND w.lastJobStatus = :expectedStatus" +
            " AND NOT EXISTS (SELECT 1 FROM job j WHERE j.workspace = w AND j.status IN :activeStatuses)")
    int repairStaleJobStatus(@Param("id") UUID id,
                             @Param("expectedStatus") JobStatus expectedStatus,
                             @Param("newStatus") JobStatus newStatus,
                             @Param("newDate") Date newDate,
                             @Param("activeStatuses") List<JobStatus> activeStatuses);

    // Bulk updates bypass auditing callbacks, so retain their timestamp and actor explicitly. The
    // conditional audit assignments preserve the no-op behavior of a managed entity update. Use the
    // JVM clock, like @UpdateTimestamp, rather than a database transaction-start timestamp. Callers
    // holding a workspace must also update that instance: bulk updates do not refresh managed entities.
    @Transactional
    @Modifying
    @Query("update workspace w set w.lastJobStatus = :status, w.lastJobDate = :date, "
            + "w.updatedDate = case when w.lastJobStatus is distinct from :status or w.lastJobDate is distinct from :date "
            + "then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.lastJobStatus is distinct from :status or w.lastJobDate is distinct from :date "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int updateLastJobStatus(@Param("id") UUID id, @Param("status") JobStatus status, @Param("date") Date date);

    @Transactional
    @Modifying
    @Query("update workspace w set w.policyHardViolations = :hard, w.policySoftViolations = :soft, "
            + "w.policyComplianceStatus = :status, "
            + "w.updatedDate = case when w.policyHardViolations is distinct from :hard "
            + "or w.policySoftViolations is distinct from :soft or w.policyComplianceStatus is distinct from :status "
            + "then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.policyHardViolations is distinct from :hard "
            + "or w.policySoftViolations is distinct from :soft or w.policyComplianceStatus is distinct from :status "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int updatePolicyCompliance(@Param("id") UUID id, @Param("hard") int hard, @Param("soft") int soft,
                               @Param("status") PolicyComplianceStatus status);

    @Transactional
    @Modifying
    @Query("update workspace w set w.locked = :locked, w.lockDescription = :description, "
            + "w.updatedDate = case when w.locked is distinct from :locked or w.lockDescription is distinct from :description "
            + "then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.locked is distinct from :locked or w.lockDescription is distinct from :description "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int updateLockState(@Param("id") UUID id, @Param("locked") boolean locked, @Param("description") String description);

    @Transactional
    @Modifying
    @Query("update workspace w set w.deleted = true, w.name = :name, "
            + "w.updatedDate = case when w.deleted = false or w.name is distinct from :name "
            + "then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.deleted = false or w.name is distinct from :name "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int markDeletedAndRename(@Param("id") UUID id, @Param("name") String name);

    @Transactional
    @Modifying
    @Query("update workspace w set w.deleted = true, w.updatedDate = :#{new java.util.Date()}, "
            + "w.updatedBy = coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) "
            + "where w.id = :id")
    int markDeleted(@Param("id") UUID id);

    @Transactional
    @Modifying
    @Query("update workspace w set w.source = :source, "
            + "w.updatedDate = case when w.source is distinct from :source then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.source is distinct from :source "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int updateSource(@Param("id") UUID id, @Param("source") String source);

    @Transactional
    @Modifying
    @Query("update workspace w set w.terraformVersion = :version, "
            + "w.updatedDate = case when w.terraformVersion is distinct from :version then :#{new java.util.Date()} else w.updatedDate end, "
            + "w.updatedBy = case when w.terraformVersion is distinct from :version "
            + "then coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy) else w.updatedBy end "
            + "where w.id = :id")
    int updateTerraformVersion(@Param("id") UUID id, @Param("version") String version);

    Workspace getByOrganizationNameAndName(String organizationName, String workspaceName);

    // Duplicate workspace name checks. The comparison ignores case so that names like "Payments" and
    // "payments" count as the same workspace on every database, not only on case-insensitive collations.
    // They filter on the organization_id column instead of joining the organization by name, and only
    // answer yes or no, so no workspace (or its eager associations) is loaded. Soft-deleted workspaces are
    // left out by the entity's @SQLRestriction. The "(organization_id, name)" unique constraint is
    // DEFERRABLE INITIALLY DEFERRED, and Elide flushes a create or rename before its PRECOMMIT hooks run,
    // so the workspace being validated can already be in the table: callers that have its id must use the
    // IdNot form to leave it out. An exists query can't throw IncorrectResultSizeDataAccessException.
    boolean existsByOrganizationIdAndNameIgnoreCase(UUID organizationId, String name);

    boolean existsByOrganizationIdAndNameIgnoreCaseAndIdNot(UUID organizationId, String name, UUID id);

    Optional<List<Workspace>> findWorkspacesByOrganizationNameAndNameStartingWith(String organizationName, String workspaceNameStartingWidth);

    @Query("""
            select w from workspace w where w.organization = :organization and w.deleted = false
              and exists (select 1 from job j where j.workspace = w and j.deleted = false)
            """)
    List<Workspace> findWorkspacesWithJobs(@Param("organization") Organization organization);

    // Check for retained jobs in the write itself. Keep lastJobDate and audit only actual status changes.
    @Modifying
    @Query("""
            update workspace w
               set w.lastJobStatus = io.terrakube.api.rs.job.JobStatus.NeverExecuted,
                   w.updatedDate = :#{new java.util.Date()},
                   w.updatedBy = coalesce(:#{@auditorProvider.getCurrentAuditor().orElse(null)}, w.updatedBy)
             where w.organization = :organization and w.deleted = false
               and (w.lastJobStatus is null or w.lastJobStatus <> io.terrakube.api.rs.job.JobStatus.NeverExecuted)
               and not exists (select 1 from job j where j.workspace = w and j.deleted = false)
            """)
    int resetStatusForWorkspacesWithoutJobs(@Param("organization") Organization organization);

    List<Workspace> findAllByProject_Id(UUID projectId);

    @Query("SELECT w FROM workspace w JOIN FETCH w.webhookRows "
            + "WHERE EXISTS (SELECT wh.id FROM webhook wh WHERE wh.workspace = w AND wh.migratedV2 = true)")
    List<Workspace> findAllWithMigratedWebhook();

    @Query("SELECT DISTINCT w.source FROM workspace w JOIN w.webhookRows wh WHERE wh.migratedV2 = true")
    List<String> findSourcesWithMigratedWebhook();

    default List<Workspace> findByNormalizedSourceWithMigratedWebhook(String normalizedSource) {
        if (normalizedSource == null) {
            return List.of();
        }
        return findAllWithMigratedWebhook().stream()
                .filter(w -> normalizedSource.equalsIgnoreCase(io.terrakube.api.plugin.vcs.RepoUrlNormalizer.normalize(w.getSource())))
                .toList();
    }

    /**
     * Locks the workspace's row for the rest of the transaction, as a plain SELECT ... FOR
     * UPDATE. Bounded to 5s, matching OrganizationRepository.lockForUpdate - an unbounded wait
     * would hold a connection from the pool indefinitely under contention.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"))
    @Query("SELECT w FROM workspace w WHERE w.id = :id")
    Optional<Workspace> lockForUpdate(@Param("id") UUID id);

    /**
     * Writes only the three cost-tracking columns via native SQL so callers cannot overwrite unrelated workspace fields,
     * and standard JPA entity saves (with {@code insertable = false, updatable = false}) cannot overwrite cost columns.
     */
    @Modifying
    @Query(value = "UPDATE workspace SET current_monthly_cost = :cost, cost_currency = :currency, cost_updated_at = :updatedAt WHERE id = :id",
            nativeQuery = true)
    int updateCost(@Param("id") String id,
                   @Param("cost") BigDecimal cost,
                   @Param("currency") String currency,
                   @Param("updatedAt") Date updatedAt);

    List<Workspace> findAllByOrganization(Organization organization);

    interface WorkspaceCostAggregate {
        UUID getProjectId();

        String getProjectName();

        String getCostCurrency();

        long getTotalCount();

        long getPricedCount();

        BigDecimal getTotalCost();
    }

    @Query("SELECT p.id AS projectId, p.name AS projectName, w.costCurrency AS costCurrency, "
            + "COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost "
            + "FROM workspace w LEFT JOIN w.project p "
            + "WHERE w.organization.id = :organizationId "
            + "GROUP BY p.id, p.name, w.costCurrency")
    List<WorkspaceCostAggregate> aggregateOrganizationCostsForSuperUser(@Param("organizationId") UUID organizationId);

    @Query("SELECT p.id AS projectId, p.name AS projectName, w.costCurrency AS costCurrency, "
            + "COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost "
            + "FROM workspace w JOIN w.project p "
            + "WHERE w.organization.id = :organizationId AND p.id = :projectId "
            + "GROUP BY p.id, p.name, w.costCurrency")
    List<WorkspaceCostAggregate> aggregateProjectCostsForSuperUser(
            @Param("organizationId") UUID organizationId,
            @Param("projectId") UUID projectId);

    @Query("SELECT p.id AS projectId, p.name AS projectName, w.costCurrency AS costCurrency, "
            + "COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost "
            + "FROM workspace w LEFT JOIN w.project p "
            + "WHERE w.organization.id = :organizationId "
            + "AND ((:hasOrgTeam = true AND (p IS NULL OR :canManageAllWorkspaces = true)) "
            + "  OR (p IS NOT NULL AND EXISTS (SELECT 1 FROM project_access pa WHERE pa.project = p AND pa.name IN :groups)) "
            + "  OR EXISTS (SELECT 1 FROM access a WHERE a.workspace = w AND a.name IN :groups)) "
            + "GROUP BY p.id, p.name, w.costCurrency")
    List<WorkspaceCostAggregate> aggregateOrganizationCostsForGroups(
            @Param("organizationId") UUID organizationId,
            @Param("groups") Collection<String> groups,
            @Param("hasOrgTeam") boolean hasOrgTeam,
            @Param("canManageAllWorkspaces") boolean canManageAllWorkspaces);

    @Query("SELECT p.id AS projectId, p.name AS projectName, w.costCurrency AS costCurrency, "
            + "COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost "
            + "FROM workspace w JOIN w.project p "
            + "WHERE w.organization.id = :organizationId AND p.id = :projectId "
            + "AND ((:hasOrgTeam = true AND :canManageAllWorkspaces = true) "
            + "  OR EXISTS (SELECT 1 FROM project_access pa WHERE pa.project = p AND pa.name IN :groups) "
            + "  OR EXISTS (SELECT 1 FROM access a WHERE a.workspace = w AND a.name IN :groups)) "
            + "GROUP BY p.id, p.name, w.costCurrency")
    List<WorkspaceCostAggregate> aggregateProjectCostsForGroups(
            @Param("organizationId") UUID organizationId,
            @Param("projectId") UUID projectId,
            @Param("groups") Collection<String> groups,
            @Param("hasOrgTeam") boolean hasOrgTeam,
            @Param("canManageAllWorkspaces") boolean canManageAllWorkspaces);

    @Query("SELECT COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost, w.costCurrency AS costCurrency "
            + "FROM workspace w "
            + "WHERE w.organization.id = :organizationId AND w.project IS NULL "
            + "GROUP BY w.costCurrency")
    List<WorkspaceCostAggregate> aggregateUnassignedCostsForSuperUser(@Param("organizationId") UUID organizationId);

    @Query("SELECT COUNT(w.id) AS totalCount, COUNT(w.currentMonthlyCost) AS pricedCount, "
            + "COALESCE(SUM(w.currentMonthlyCost), 0) AS totalCost, w.costCurrency AS costCurrency "
            + "FROM workspace w "
            + "WHERE w.organization.id = :organizationId AND w.project IS NULL "
            + "AND (:hasOrgTeam = true OR EXISTS (SELECT 1 FROM access a WHERE a.workspace = w AND a.name IN :groups)) "
            + "GROUP BY w.costCurrency")
    List<WorkspaceCostAggregate> aggregateUnassignedCostsForGroups(
            @Param("organizationId") UUID organizationId,
            @Param("groups") Collection<String> groups,
            @Param("hasOrgTeam") boolean hasOrgTeam);

    @Query("SELECT DISTINCT pa.project.id FROM project_access pa "
            + "WHERE pa.project.organization.id = :organizationId AND pa.name IN :groups")
    Set<UUID> findAccessibleProjectIds(
            @Param("organizationId") UUID organizationId,
            @Param("groups") Collection<String> groups);
}
