package io.terrakube.api.repository;

import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.implementation.Version;
import org.springframework.data.jpa.repository.JpaRepository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public interface ProviderVersionRepository extends JpaRepository<Version, UUID> {
    List<Version> findAllByProviderId(UUID providerId);
    long deleteByProviderId(UUID providerId);

    // A platform with no public key is still missing. Project identities only, even for large keys.
    // Read the first character on the usual path. Only old keys with leading whitespace need
    // scanning for all-blank multiline values. Never send the key contents back in this projection.
    record ImportedPlatform(String version, VersionStatus status, String os, String arch) {
        // Match String.isBlank() in repairMissingKey, including control and Unicode whitespace.
        private static final String WHITESPACE = IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
                .filter(Character::isWhitespace).mapToObj(Character::toString).collect(Collectors.joining());
        private static final String SPACES = " ".repeat(WHITESPACE.length());
    }

    @Query("""
            select v.versionNumber, v.status, i.os, i.arch
            from version v left join v.implementation i
                on i.asciiArmor is not null
                and case when length(trim(translate(substring(i.asciiArmor, 1, 1), :whitespace, :spaces))) > 0 then 1
                         else length(trim(translate(i.asciiArmor, :whitespace, :spaces)))
                    end > 0
            where v.provider.id = :providerId
            """)
    List<ImportedPlatform> importedPlatformsWithKeys(@Param("providerId") UUID providerId,
            @Param("whitespace") String whitespace, @Param("spaces") String spaces);

    default List<ImportedPlatform> importedPlatforms(UUID providerId) {
        return importedPlatformsWithKeys(providerId, ImportedPlatform.WHITESPACE, ImportedPlatform.SPACES);
    }

    // The provider lock alone cannot prevent deletion of one version. Lock just the target rows
    // in a consistent order, then fetch their platforms. PostgreSQL cannot lock the outer join.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select v.id from version v
            where v.provider.id = :providerId and v.versionNumber in :numbers order by v.id
            """)
    List<UUID> lockImportTargets(@Param("providerId") UUID providerId, @Param("numbers") List<String> numbers);

    @Query("select v from version v left join fetch v.implementation where v.id in :ids")
    List<Version> findWithPlatforms(@Param("ids") List<UUID> ids);

    default List<Version> findImportTargets(UUID providerId, List<String> numbers) {
        var ids = lockImportTargets(providerId, numbers);
        return ids.isEmpty() ? List.of() : findWithPlatforms(ids);
    }

    List<Version> findAllBySigningKeyId(UUID signingKeyId);

    Optional<Version> findByProviderIdAndVersionNumber(UUID providerId, String versionNumber);

    /** Serializes the publish requests of one version: checksums, signature and platforms are decided under this lock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from version v where v.id = :id")
    Optional<Version> lockById(@Param("id") UUID id);
}
