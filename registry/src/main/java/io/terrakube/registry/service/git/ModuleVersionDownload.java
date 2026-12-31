package io.terrakube.registry.service.git;

/**
 * Everything needed to fetch one module version's source from its VCS: where the repository
 * lives, which version was requested, the resolved git tag (nullable, for pre-migration rows),
 * how to authenticate, and the tag/folder conventions configured on the module.
 *
 * @param commit  the object id the tag must have, null to accept any
 * @param archive where storage keeps the packed version, see {@code ModuleArchivePath}
 */
public record ModuleVersionDownload(String repository, String version, String gitTag, String vcsType,
        String vcsConnectionType, String accessToken, String tagPrefix, String folder, String commit, String archive) {

    /** An archive that is tied to no commit, stored under the version alone as before archives had one. */
    public ModuleVersionDownload(String repository, String version, String gitTag, String vcsType,
            String vcsConnectionType, String accessToken, String tagPrefix, String folder) {
        this(repository, version, gitTag, vcsType, vcsConnectionType, accessToken, tagPrefix, folder, null, version);
    }
}
