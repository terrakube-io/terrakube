package io.terrakube.api.repository;

import io.terrakube.api.rs.vcs.Vcs;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Date;
import java.util.List;
import java.util.UUID;

public interface VcsRepository extends JpaRepository<Vcs, UUID> {
    /** Callback ids are not unique; see VcsOAuthStateService.consume. */
    List<Vcs> findAllByCallback(String callback);
    
    Vcs findFirstByClientId(String clientId);

    /** Stores a new pending OAuth state, touching only these two columns. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update vcs v set v.oauthStateHash = :hash, v.oauthStateExpiration = :expiration where v.id = :id")
    int storeOAuthState(@Param("id") UUID id, @Param("hash") String hash, @Param("expiration") Date expiration);

    /**
     * Clears the pending OAuth state if it matches and has not expired; 1 means this caller used it. The persistence
     * context is cleared so that a later save of a loaded Vcs cannot write the old state back.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update vcs v set v.oauthStateHash = null, v.oauthStateExpiration = null "
            + "where v.id = :id and v.oauthStateHash = :hash and v.oauthStateExpiration > :now")
    int consumeOAuthState(@Param("id") UUID id, @Param("hash") String hash, @Param("now") Date now);
}
