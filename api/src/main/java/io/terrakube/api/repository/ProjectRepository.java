package io.terrakube.api.repository;

import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.agent.Agent;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface ProjectRepository extends JpaRepository<Project, UUID> {

    boolean existsByDefaultAgent(Agent agent);

    @Query("select p.organization.id from project p where p.id = :id")
    Optional<UUID> findOrganizationId(@Param("id") UUID id);

    @QueryHints(@QueryHint(name = "org.hibernate.flushMode", value = "COMMIT"))
    @Query("select p.organization.id from project p where p.id = :id")
    Optional<UUID> findOrganizationIdWithoutFlush(@Param("id") UUID id);
}
