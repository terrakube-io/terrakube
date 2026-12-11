package io.terrakube.api.repository;

import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.provider.Provider;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ProviderRepository extends JpaRepository<Provider, UUID> {
    List<Provider> findByOrganizationId(UUID organizationId);
    List<Provider> findByOrganizationIn(List<Organization> organizations);

    boolean existsByOrganizationIdAndNameIgnoreCaseAndIdNot(UUID organizationId, String name, UUID id);

    java.util.Optional<Provider> findByOrganizationIdAndName(UUID organizationId, String name);
}
