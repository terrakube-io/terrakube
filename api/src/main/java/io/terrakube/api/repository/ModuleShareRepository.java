package io.terrakube.api.repository;

import io.terrakube.api.rs.module.ModuleShare;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** Only for validating writes. Elide handles all grant reads and mutations. */
public interface ModuleShareRepository extends Repository<ModuleShare, UUID> {

    interface Origin {
        UUID getOwnerId();
        String getSource();
        String getFolder();
        String getTagPrefix();
    }

    // Serialize grant creation and changes of origin on the same row. Project the *stored* origin
    // instead of returning the potentially stale or already edited managed Module.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"),
            @QueryHint(name = "org.hibernate.flushMode", value = "COMMIT")
    })
    @Query("select m.id from module m where m.id = :id")
    Optional<UUID> lockModuleId(@Param("id") UUID id);

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("select m.organization.id as ownerId, m.source as source, m.folder as folder, m.tagPrefix as tagPrefix "
            + "from module m where m.id = :id")
    Optional<Origin> readOrigin(@Param("id") UUID id);

    // A projection with organization.id in the locking query would lock the entire organization.
    default Optional<Origin> lockOrigin(UUID id) {
        return lockModuleId(id).flatMap(this::readOrigin);
    }

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    boolean existsByModuleId(UUID moduleId);

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    boolean existsByModuleIdAndConsumerId(UUID moduleId, String consumerId);

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("select o.id from organization o where o.id = :id and o.disabled = false")
    Optional<UUID> enabledConsumer(@Param("id") UUID id);
}
