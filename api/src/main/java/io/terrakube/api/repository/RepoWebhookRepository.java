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

import io.terrakube.api.rs.webhook.RepoWebhook;

public interface RepoWebhookRepository extends JpaRepository<RepoWebhook, UUID> {
    Optional<RepoWebhook> findByRepositoryUrl(String repositoryUrl);

    @Query("SELECT r.repositoryUrl FROM repo_webhook r")
    List<String> findAllRepositoryUrls();

    // Serialize the short check-and-insert section for one shared webhook. The database unique
    // constraint remains the final invariant, while this lock makes concurrent duplicates observe
    // and reuse the first delivery without relying on a constraint exception for normal control flow.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000"))
    @Query("SELECT r.id FROM repo_webhook r WHERE r.id = :id")
    Optional<UUID> lockForDeliveryEnqueue(@Param("id") UUID id);
}
