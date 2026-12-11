package io.terrakube.api.repository;

import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ProviderSigningKeyRepository extends JpaRepository<ProviderSigningKey, UUID> {
    List<ProviderSigningKey> findAllByOrganizationId(UUID organizationId);

    boolean existsByOrganizationIdAndKeyIdAndIdNot(UUID organizationId, String keyId, UUID id);
}
