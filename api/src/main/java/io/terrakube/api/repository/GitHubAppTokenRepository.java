package io.terrakube.api.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.rs.vcs.GitHubAppToken;

@Repository
public interface GitHubAppTokenRepository extends JpaRepository<GitHubAppToken, UUID> {
    GitHubAppToken findByAppIdAndInstallationId(String appId, String installationId);
    
    GitHubAppToken findByAppIdAndOwner(String appId, String owner);

    // Own transaction: a unique constraint violation must not mark the caller's transaction rollback-only.
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    <S extends GitHubAppToken> S saveAndFlush(S gitHubAppToken);
}
