package io.terrakube.registry.service.module;

import io.terrakube.registry.service.git.ModuleVersionDownload;

import java.util.List;

public interface ModuleService {

    List<String> getAvailableVersions(String organizationName, String moduleName, String providerName);

    /** True when the version was removed (or cannot be a version at all); unknown versions are not removed. */
    boolean isVersionRemoved(String organizationName, String moduleName, String providerName, String version);

    /** Drops this replica's cached version list, e.g. after it offered a version that turned out to be removed. */
    void evictAvailableVersions(String organizationName, String moduleName, String providerName);

    String getModuleVersionPath(String organizationName, String moduleName, String providerName, String version);

    /** Resolve credentials for one exact module ID, folder and published Git object. */
    ModuleVersionDownload sharedSource(SharedModuleAccess.Tag release);

    void updateModuleDownloadCount(String organizationName, String moduleName, String providerName);
}
