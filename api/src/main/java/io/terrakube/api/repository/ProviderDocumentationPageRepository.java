package io.terrakube.api.repository;

import io.terrakube.api.rs.provider.documentation.ProviderDocumentationPage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface ProviderDocumentationPageRepository extends JpaRepository<ProviderDocumentationPage, UUID> {

    List<ProviderDocumentationPage> findAllByDocumentationId(UUID documentationId);

    /** Removes every page of a set at once, so that a replacement can insert pages with the same kind and slug. */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("delete from provider_documentation_page p where p.documentation.id = :documentationId")
    int deleteAllOfDocumentation(@Param("documentationId") UUID documentationId);
}
