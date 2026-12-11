package io.terrakube.api.repository;

import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ProviderDocumentationRepository extends JpaRepository<ProviderDocumentation, UUID> {
}
