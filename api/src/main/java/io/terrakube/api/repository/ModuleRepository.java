package io.terrakube.api.repository;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.vcs.VcsType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.rs.module.Module;

public interface ModuleRepository extends JpaRepository<Module, UUID> {

    List<Module> findByOrganizationId(UUID organizationId);
    List<Module> findByOrganizationIn(List<Organization> organizations);
    List<Module> findAllByOrganizationIdAndNameAndProvider(UUID organizationId, String name, String provider);

    @Query("SELECT m FROM module m WHERE m.id = :id AND m.organization.id = :org "
            + "AND m.organization.disabled = false")
    Optional<Module> findPreviewSource(@Param("org") UUID organizationId, @Param("id") UUID moduleId);

    // Serialize publication, tag refresh and owner changes on the same module row. Read the stored
    // owner before Elide flushes an organization transfer, without locking a shared VCS connection.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "org.hibernate.flushMode", value = "COMMIT")
    })
    @Query("select m.id from module m where m.id = :id")
    Optional<UUID> lockPreviewModuleId(@Param("id") UUID moduleId);

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("select m.organization.id from module m where m.id = :id")
    Optional<UUID> findPreviewOwner(@Param("id") UUID moduleId);

    // Selecting organization.id under the lock would lock the organization instead of the module.
    default Optional<UUID> lockPreviewOwner(UUID moduleId) {
        return lockPreviewModuleId(moduleId).flatMap(this::findPreviewOwner);
    }

    // The module refresh poller (ModuleRefreshPoller) and its writes (ModuleRefreshTransactions).
    // next_refresh NULL means due now; a claimed module holds its lease expiry there, so every write of
    // a refresh result is keyed on that exact lease and becomes a no-op once another claim replaced it.

    // NULLS FIRST is spelled out: PostgreSQL sorts NULLs last by default, and new or changed modules
    // (NULL) should not wait behind the backlog.
    @Query("SELECT m.id FROM module m WHERE m.organization.disabled = false "
            + "AND (m.nextRefresh IS NULL OR m.nextRefresh <= :now) ORDER BY m.nextRefresh ASC NULLS FIRST")
    List<UUID> findDueIds(@Param("now") Date now, Pageable pageable);

    // Atomic claim: only one replica's UPDATE can match a due row, the others see 0.
    @Modifying(clearAutomatically = true)
    @Query("UPDATE module m SET m.nextRefresh = :lease, m.refreshClaimId = :claimId "
            + "WHERE m.id = :id AND (m.nextRefresh IS NULL OR m.nextRefresh <= :now)")
    int claim(@Param("id") UUID id, @Param("lease") Date lease,
            @Param("claimId") UUID claimId, @Param("now") Date now);

    // Hands claimed modules back when they could not be queued, so they are due on the next tick.
    @Modifying(clearAutomatically = true)
    @Query("UPDATE module m SET m.nextRefresh = :now, m.refreshClaimId = NULL "
            + "WHERE m.id IN :ids AND m.nextRefresh = :lease AND m.refreshClaimId = :claimId")
    int releaseLeases(@Param("ids") List<UUID> ids, @Param("lease") Date lease,
            @Param("claimId") UUID claimId, @Param("now") Date now);

    // First write of a successful refresh: takes the row lock and proves the lease is still ours, before
    // the caller reads and inserts versions. Neither this nor finishRefresh clears the persistence context:
    // the caller loads the module in between and keeps using it. Refresh results never go through an
    // entity save, which would also move updatedDate on every refresh.
    @Modifying
    @Query("UPDATE module m SET m.lastRefresh = :now, m.refreshRevision = m.refreshRevision + 1, m.refreshClaimId = NULL "
            + "WHERE m.id = :id AND m.nextRefresh = :lease AND m.refreshClaimId = :claimId")
    int markRefreshed(@Param("id") UUID id, @Param("lease") Date lease,
            @Param("claimId") UUID claimId, @Param("now") Date now);

    @Modifying
    @Query("UPDATE module m SET m.nextRefresh = :next, m.lastRefreshError = NULL, "
            + "m.lastTagDetectedAt = :lastTagDetectedAt WHERE m.id = :id")
    int finishRefresh(@Param("id") UUID id, @Param("next") Date next,
            @Param("lastTagDetectedAt") Date lastTagDetectedAt);

    @Modifying(clearAutomatically = true)
    @Query("UPDATE module m SET m.nextRefresh = :next, m.lastRefresh = :now, m.lastRefreshError = :error, "
            + "m.refreshRevision = m.refreshRevision + 1, m.refreshClaimId = NULL "
            + "WHERE m.id = :id AND m.nextRefresh = :lease AND m.refreshClaimId = :claimId")
    int recordFailure(@Param("id") UUID id, @Param("lease") Date lease, @Param("claimId") UUID claimId,
            @Param("next") Date next, @Param("now") Date now, @Param("error") String error);

    // The newest served version, written by the version recalculation (ModuleLatestVersion) after a refresh
    // and after a version change. A targeted UPDATE, not an entity save: the module the recalculation ran
    // on was loaded before this write, so a save would also write fields the API changed in between
    // (e.g. description) back to their older values.
    @Transactional
    @Modifying
    @Query("UPDATE module m SET m.latestVersion = :latestVersion WHERE m.id = :id")
    int updateLatestVersion(@Param("id") UUID id, @Param("latestVersion") String latestVersion);

    // Manual sync. A refresh still running under the old lease then writes nothing, and the module is
    // claimed again on the next tick.
    @Modifying(clearAutomatically = true)
    @Query("UPDATE module m SET m.nextRefresh = NULL, m.refreshClaimId = NULL "
            + "WHERE m.id = :id AND m.organization.id = :organizationId")
    int markDue(@Param("id") UUID id, @Param("organizationId") UUID organizationId);

    @Query("SELECT m.refreshRevision FROM module m WHERE m.id = :id")
    long refreshRevisionAtSync(@Param("id") UUID id);

    // Elide still needs the managed edits and the stored owner and source for its PREFLUSH checks.
    @Modifying
    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("UPDATE module m SET m.nextRefresh = NULL, m.refreshClaimId = NULL WHERE m.id = :id")
    void markDueOnSourceChange(@Param("id") UUID id);

    // Webhook-triggered refresh (RepoWebhookService). No clearing: it runs inside webhook transactions that keep
    // using the entities they loaded, and no module entity is saved there.
    @Modifying
    @Query("UPDATE module m SET m.nextRefresh = NULL, m.refreshClaimId = NULL "
            + "WHERE m.id IN :ids")
    int markDueIds(@Param("ids") List<UUID> ids);

    @Query("SELECT m.id, m.source, m.tagPrefix FROM module m "
            + "WHERE m.normalizedSource = :source AND m.organization.disabled = false")
    List<Object[]> findTagTargets(@Param("source") String source);

    @EntityGraph(attributePaths = {"organization", "vcs", "vcs.organization"})
    @Query("SELECT m FROM module m WHERE m.normalizedSource = :source "
            + "AND m.organization.disabled = false AND m.vcs.vcsType IN :types "
            + "AND m.vcs.organization.id = m.organization.id")
    List<Module> findByNormalizedSourceAndVcsTypes(@Param("source") String source, @Param("types") Set<VcsType> types);

    @Query("SELECT DISTINCT m.source FROM module m WHERE m.organization.disabled = false AND m.vcs.vcsType IN :types")
    List<String> findSourcesWithVcsTypeIn(@Param("types") Set<VcsType> types);

    // Back the module.refresh.overdue.* gauges (ModuleRefreshMetrics). MIN skips NULLs, so modules that
    // are due because they are new or changed count with age 0.
    @Query("SELECT COUNT(m) FROM module m WHERE m.organization.disabled = false "
            + "AND (m.nextRefresh IS NULL OR m.nextRefresh <= :now)")
    long countOverdue(@Param("now") Date now);

    @Query("SELECT MIN(m.nextRefresh) FROM module m WHERE m.organization.disabled = false AND m.nextRefresh <= :now")
    Date findOldestOverdue(@Param("now") Date now);
}
