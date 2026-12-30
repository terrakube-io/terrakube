package io.terrakube.api.repository;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.provider.Provider;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ProviderRepository extends JpaRepository<Provider, UUID> {
    List<Provider> findByOrganizationId(UUID organizationId);
    List<Provider> findByOrganizationIn(List<Organization> organizations);

    boolean existsByOrganizationIdAndNameIgnoreCaseAndIdNot(UUID organizationId, String name, UUID id);

    Optional<Provider> findByOrganizationIdAndName(UUID organizationId, String name);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p.id from provider p where p.id = :providerId")
    Optional<UUID> lockImport(@Param("providerId") UUID providerId);

    @Query("""
            select p.id from provider p where p.imported = true and p.hosted = false
            and p.registryNamespace is not null and trim(p.registryNamespace) <> ''
            """)
    List<UUID> importedProviderIds();
}
