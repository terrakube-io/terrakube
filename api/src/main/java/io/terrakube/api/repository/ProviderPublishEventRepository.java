package io.terrakube.api.repository;

import io.terrakube.api.rs.provider.event.ProviderPublishEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ProviderPublishEventRepository extends JpaRepository<ProviderPublishEvent, UUID> {
    List<ProviderPublishEvent> findAllByOrganizationIdAndProviderNameOrderByCreatedDateAsc(UUID organizationId, String providerName);
}
