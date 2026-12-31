package io.terrakube.api.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.rs.vcs.GitHubAppToken;

@Repository
public interface GitHubAppTokenRepository extends JpaRepository<GitHubAppToken, UUID> {
    GitHubAppToken findByVcsIdAndAppIdAndOwner(UUID vcsId, String appId, String owner);

    // A unique-key race must roll back only this insert, even when a caller is in a transaction.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    default GitHubAppToken insertToken(GitHubAppToken row) {
        return saveAndFlush(row);
    }

    // An outer repeatable-read transaction may still have a snapshot from before the winning insert.
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    default GitHubAppToken findAfterConcurrentInsert(UUID vcsId, String appId, String owner) {
        return findByVcsIdAndAppIdAndOwner(vcsId, appId, owner);
    }
}
