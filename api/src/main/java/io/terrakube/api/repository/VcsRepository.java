package io.terrakube.api.repository;

import io.terrakube.api.rs.vcs.Vcs;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Pageable;
import java.util.Optional;
import java.util.Date;
import java.util.List;
import java.util.UUID;

public interface VcsRepository extends JpaRepository<Vcs, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from vcs v where v.id = :id")
    Optional<Vcs> lockForRefresh(@Param("id") UUID id);

    @Query("""
            select v.id from vcs v
            where v.vcsType in (GITLAB, BITBUCKET, AZURE_DEVOPS)
              and (v.connectionType is null or v.connectionType = OAUTH)
              and v.refreshToken is not null and v.refreshToken <> ''
              and (v.refreshAfter is null or v.refreshAfter <= :now)
              and (v.status = ERROR or (v.status = COMPLETED and
                   (v.tokenExpiration is null or v.tokenExpiration <= :deadline)))
            order by v.tokenExpiration, v.id
            """)
    List<UUID> dueForRefresh(@Param("now") Date now, @Param("deadline") Date deadline, Pageable limit);

    /** Callback ids are not unique; see VcsOAuthStateService.consume. */
    List<Vcs> findAllByCallback(String callback);
    
    Vcs findFirstByClientId(String clientId);

    /** Stores a new pending OAuth state, touching only these two columns. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update vcs v set v.oauthStateHash = :hash, v.oauthStateExpiration = :expiration where v.id = :id")
    int storeOAuthState(@Param("id") UUID id, @Param("hash") String hash, @Param("expiration") Date expiration);

    // A null expiry prevents replay. Keep the hash only while exchanging an authorization code.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update vcs v set v.oauthStateHash = :attempt, v.oauthStateExpiration = null "
            + "where v.id = :id and v.oauthStateHash = :hash and v.oauthStateExpiration > :now")
    int consumeOAuthState(@Param("id") UUID id, @Param("hash") String hash, @Param("now") Date now,
            @Param("attempt") String attempt);

    @Modifying
    @Query("update vcs v set v.oauthStateHash = null, v.oauthStateExpiration = null where v.id = :id")
    void invalidateOAuthState(@Param("id") UUID id);
}
