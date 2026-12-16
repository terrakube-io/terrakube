package io.terrakube.api.repository;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;

public interface WebhookRepository extends JpaRepository<Webhook, UUID> {

    // Webhooks whose workspace is backed by one of the given VCS types. workspace and vcs are
    // eagerly fetched so the poller can read them outside an open session. The Workspace entity is
    // annotated with @SQLRestriction("deleted = false"), so deleted workspaces are excluded.
    @Query("SELECT wh FROM webhook wh JOIN FETCH wh.workspace w JOIN FETCH w.vcs v WHERE v.vcsType IN :types")
    List<Webhook> findByWorkspaceVcsTypeIn(@Param("types") List<VcsType> types);

    /**
     * Returns all non-migrated v1 webhooks for workspaces backed by one of the given VCS types.
     * Soft-deleted workspaces are excluded automatically by {@link Webhook}'s {@code @SQLRestriction}.
     */
    @Query("SELECT wh FROM webhook wh JOIN FETCH wh.workspace w JOIN FETCH w.vcs v "
            + "WHERE wh.migratedV2 = false AND v.vcsType IN :types ORDER BY wh.id")
    List<Webhook> findUnmigratedV1Webhooks(@Param("types") Set<VcsType> types);

    @Query("SELECT COUNT(wh) FROM webhook wh JOIN wh.workspace w JOIN w.vcs v "
            + "WHERE wh.migratedV2 = false AND v.vcsType IN :types")
    long countUnmigratedV1Webhooks(@Param("types") Set<VcsType> types);

    /**
     * Returns already-migrated v2 webhooks that still need startup follow-up: either their shared
     * repository webhook sync failed ({@code syncError != null}) or their legacy v1 remote hook was
     * not confirmed deleted yet ({@code remoteHookId != null}).
     */
    @Query("SELECT wh FROM webhook wh JOIN FETCH wh.workspace w JOIN FETCH w.vcs v "
            + "WHERE wh.migratedV2 = true AND (wh.syncError IS NOT NULL OR (wh.remoteHookId IS NOT NULL AND wh.remoteHookId <> '')) "
            + "AND v.vcsType IN :types ORDER BY wh.id")
    List<Webhook> findMigratedWebhooksNeedingRetry(@Param("types") Set<VcsType> types);

    /**
     * Counts the migrated v2 webhooks of a workspace, including one that was soft-deleted in the current
     * transaction. A native query, because the {@code @SQLRestriction} on {@link Webhook} hides the webhook
     * of a deleted workspace.
     */
    default long countMigratedV2ByWorkspaceId(UUID workspaceId) {
        return countByWorkspaceIdIncludingDeleted(workspaceId.toString(), true);
    }

    @Query(value = "SELECT COUNT(*) FROM webhook WHERE workspace_id = :workspaceId AND migrated_v2 = :migratedV2",
            nativeQuery = true)
    long countByWorkspaceIdIncludingDeleted(@Param("workspaceId") String workspaceId,
            @Param("migratedV2") boolean migratedV2);
}
