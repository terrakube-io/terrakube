package io.terrakube.api.repository;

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

    List<Version> findAllBySigningKeyId(UUID signingKeyId);

    Optional<Version> findByProviderIdAndVersionNumber(UUID providerId, String versionNumber);

    /** Serializes the publish requests of one version: checksums, signature and platforms are decided under this lock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from version v where v.id = :id")
    Optional<Version> lockById(@Param("id") UUID id);
}
