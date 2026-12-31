package io.terrakube.api.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import io.terrakube.api.rs.module.ModuleVersion;

public interface ModuleVersionRepository extends JpaRepository<ModuleVersion, UUID> {
    long deleteByModuleId(UUID moduleId);
    
    List<ModuleVersion> findAllByModuleId(UUID moduleId);

    // Removed snapshots still belong to their original organization and can be restored.
    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("select count(v) > 0 from module_version v where v.module.id = :id "
            + "and (v.previewBranch is not null or v.previewSha256 is not null)")
    boolean hasSnapshots(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"))
    @Query("SELECT v FROM module_version v WHERE v.module.id = :id AND v.version = :version")
    Optional<ModuleVersion> lockVersionForPublication(@Param("id") UUID moduleId, @Param("version") String version);
}
