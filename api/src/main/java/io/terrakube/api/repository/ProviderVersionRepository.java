package io.terrakube.api.repository;

import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.implementation.Version;
import org.springframework.data.jpa.repository.JpaRepository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ProviderVersionRepository extends JpaRepository<Version, UUID> {
    List<Version> findAllByProviderId(UUID providerId);
    long deleteByProviderId(UUID providerId);

    // A refresh needs identity only. Keep signing keys, documentation and large URL fields out of this scan.
    record ImportedPlatform(String version, VersionStatus status, String os, String arch) {}

    @Query("""
            select v.versionNumber, v.status, i.os, i.arch
            from version v left join v.implementation i
            where v.provider.id = :providerId
            """)
    List<ImportedPlatform> importedPlatforms(@Param("providerId") UUID providerId);

    // Recheck only the versions being written, after network calls complete and the provider is locked.
    @Query("""
            select v from version v left join fetch v.implementation
            where v.provider.id = :providerId and v.versionNumber in :numbers
            """)
    List<Version> findImportTargets(@Param("providerId") UUID providerId, @Param("numbers") List<String> numbers);

    List<Version> findAllBySigningKeyId(UUID signingKeyId);

    Optional<Version> findByProviderIdAndVersionNumber(UUID providerId, String versionNumber);

    /** Serializes the publish requests of one version: checksums, signature and platforms are decided under this lock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from version v where v.id = :id")
    Optional<Version> lockById(@Param("id") UUID id);
}
