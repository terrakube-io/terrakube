package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.graphql.GraphQLRequest;
import io.terrakube.client.model.graphql.GraphQLResponse;
import io.terrakube.client.model.graphql.queries.search.module.SearchOrganizationModuleResponse;
import io.terrakube.client.model.organization.module.Module;
import io.terrakube.client.model.organization.module.ModuleAttributes;
import io.terrakube.client.model.organization.module.ModuleRequest;
import io.terrakube.client.model.organization.ssh.Ssh;
import io.terrakube.client.model.organization.vcs.github_app_token.GitHubAppToken;
import io.terrakube.client.model.response.Response;
import io.terrakube.common.storage.ModuleArchivePath;
import io.terrakube.common.vcs.VcsGitSourceValidator;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.cache.RegistryCacheKeys;
import io.terrakube.registry.service.git.InvalidModuleSourceException;
import io.terrakube.registry.service.git.ModuleVersionDownload;
import io.terrakube.registry.service.search.CommonSearchService;
import io.terrakube.registry.service.search.RegistryPathValidator;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Slf4j
@Service
@org.springframework.cache.annotation.CacheConfig(keyGenerator = "moduleRegistryKeys")
public class ModuleServiceImpl implements ModuleService {

    private static final Pattern GITHUB_OWNER_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,100}$");
    private static final Pattern GITHUB_APP_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    TerrakubeClient terrakubeClient;
    StorageService storageService;
    CommonSearchService commonSearchService;
    RegistryVcsClient registryVcsClient;
    RegistryModuleClient registryModuleClient;
    CacheManager cacheManager;
    RegistryCacheKeys registryCacheKeys;

    @Autowired
    public ModuleServiceImpl(TerrakubeClient terrakubeClient, StorageService storageService,
            CommonSearchService commonSearchService, RegistryVcsClient registryVcsClient,
            RegistryModuleClient registryModuleClient, CacheManager cacheManager,
            RegistryCacheKeys registryCacheKeys) {
        this.terrakubeClient = terrakubeClient;
        this.storageService = storageService;
        this.commonSearchService = commonSearchService;
        this.registryVcsClient = registryVcsClient;
        this.registryModuleClient = registryModuleClient;
        this.cacheManager = cacheManager;
        this.registryCacheKeys = registryCacheKeys;
    }

    // Path values travel as GraphQL variables so they can never change the query itself.
    public static final String SEARCH_ORGANIZATION_MODULE_VERSION = """
        query ($organizationFilter: String, $moduleFilter: String) {
          organization(filter: $organizationFilter) {
            edges {
              node {
                id
                name
                module(filter: $moduleFilter) {
                  edges {
                    node {
                      id
                      name
                      provider
                      version(filter: "status!=removed") {
                        edges {
                          node {
                            id
                            version
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """;

    private static final String VERSION_QUERY = """
        query ($organizationFilter: String, $moduleFilter: String, $versionFilter: String) {
          organization(filter: $organizationFilter) {
            edges {
              node {
                name
                module(filter: $moduleFilter) {
                  edges {
                    node {
                      name
                      provider
                      folder
                      version(filter: $versionFilter) {
                        edges {
                          node {
                            id
                            version
                            commit
                            gitTag
                            status%s
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """;

    // Older API replicas can answer ordinary downloads. Only a legacy fallback needs the migration key.
    public static final String SEARCH_MODULE_VERSION = VERSION_QUERY.formatted("");
    private static final String SEARCH_LEGACY_ARCHIVE = VERSION_QUERY.formatted(" legacyArchiveKey");

    /** What decides which archive a version is served from, as the API has it. */
    private record VersionRow(String id, String version, String commit, String gitTag, String folder, String status,
                              String legacyArchiveKey) {

        boolean removed() {
            return "removed".equals(status);
        }

        String archiveKey() {
            return ModuleArchivePath.of(version, id, commit, folder);
        }

        boolean matchesLegacyArchive(String organization, String module, String provider) {
            return legacyArchiveKey != null && legacyArchiveKey.equals(
                    ModuleArchivePath.legacyArchiveKey(organization, module, provider, version, id, commit, folder));
        }
    }

    // Asks for this one version rather than looking at the cached version list: with several replicas, a new
    // version must be downloadable even where /versions is still cached without it.
    @Override
    public boolean isVersionRemoved(String organizationName, String moduleName, String providerName, String version) {
        if (!isValid(organizationName, moduleName, providerName, version)) {
            return true;
        }
        VersionRow row = cachedVersion(organizationName, moduleName, providerName, version);
        return row == null || row.removed();
    }

    private static boolean isValid(String organizationName, String moduleName, String providerName, String version) {
        return RegistryPathValidator.isValidIdentifiers(organizationName, moduleName, providerName)
                && RegistryPathValidator.isValidVersion(version);
    }

    // The key is all parameters: names joined with '-' collided across organizations, e.g. org "a-b" module "c"
    // and org "a" module "b-c".
    private VersionRow cachedVersion(String organizationName, String moduleName, String providerName, String version) {
        VersionRow row = cacheManager.getCache(CacheConfig.MODULE_VERSION_CACHE)
                .get(registryCacheKeys.moduleKey(organizationName, moduleName, providerName, version), VersionRow.class);
        return row != null ? row : loadVersion(organizationName, moduleName, providerName, version, SEARCH_MODULE_VERSION);
    }

    private VersionRow loadVersion(String organizationName, String moduleName, String providerName, String version,
                                   String query) {
        Cache versions = cacheManager.getCache(CacheConfig.MODULE_VERSION_CACHE);
        // Captured before the lookup: a change hint that lands while it runs bumps the module's generation, so this
        // write goes to a key no later read builds, and the next read resolves afresh instead of seeing a stale row.
        Object key = registryCacheKeys.moduleKey(organizationName, moduleName, providerName, version);
        VersionRow row = registryModuleClient.search(new RegistryModuleClient.Query(query, Map.of(
                        "organizationFilter", "name==" + organizationName,
                        "moduleFilter", "name==" + moduleName + ";provider==" + providerName,
                        "versionFilter", "version==" + version)))
                .data().organization().edges().stream()
                .map(RegistryModuleClient.Edge::node)
                .filter(organization -> organizationName.equals(organization.name()))
                .flatMap(organization -> organization.module().edges().stream())
                .map(RegistryModuleClient.Edge::node)
                .filter(module -> moduleName.equals(module.name()) && providerName.equals(module.provider()))
                .flatMap(module -> module.version().edges().stream()
                        .map(RegistryModuleClient.Edge::node)
                        .filter(node -> version.equals(node.version()))
                        .map(node -> new VersionRow(node.id(), version, node.commit(), node.gitTag(), module.folder(),
                                node.status(), node.legacyArchiveKey())))
                .min(Comparator.comparing((VersionRow found) -> !found.removed()).thenComparing(VersionRow::id))
                .orElse(null);
        if (row == null) {
            versions.evict(key);
        } else {
            versions.put(key, row);
        }
        return row;
    }

    @CacheEvict(cacheNames = {CacheConfig.MODULE_VERSIONS_CACHE})
    @Override
    public void evictAvailableVersions(String organizationName, String moduleName, String providerName) {
        log.info("Evicting cached versions of module {}/{} in organization {}", moduleName, providerName, organizationName);
    }

    @Cacheable(cacheNames = {CacheConfig.MODULE_VERSIONS_CACHE}, sync = true)
    @Override
    public List<String> getAvailableVersions(String organizationName, String moduleName, String providerName) {
        if (!RegistryPathValidator.isValidIdentifier(organizationName)
                || !RegistryPathValidator.isValidIdentifier(moduleName)
                || !RegistryPathValidator.isValidIdentifier(providerName)) {
            log.warn("Rejected invalid module lookup parameters: {}/{}/{}", organizationName, moduleName, providerName);
            return Collections.emptyList();
        }
        log.info("Search Module versions {}/{} in Organization {}", moduleName, providerName, organizationName);

        GraphQLRequest query = new GraphQLRequest(SEARCH_ORGANIZATION_MODULE_VERSION, Map.of(
                "organizationFilter", "name==" + organizationName,
                "moduleFilter", "name==" + moduleName + ";provider==" + providerName));

        AtomicInteger count = new AtomicInteger();
        List<String> definitionVersions = new ArrayList<>();

        GraphQLResponse<SearchOrganizationModuleResponse> moduleVersionResponse = terrakubeClient.searchOrganizationModules(query);
        var orgEdges = moduleVersionResponse.getData().getOrganization().getEdges().stream()
                .filter(edge -> edge != null && edge.getNode() != null && organizationName.equals(edge.getNode().getName()))
                .toList();
        if (orgEdges.size() != 1) {
            log.warn("Expected 1 organization matching '{}' for module versions, found {}", organizationName, orgEdges.size());
            return Collections.emptyList();
        }

        orgEdges.get(0).getNode().getModule().getEdges().stream()
                .filter(moduleEdge -> moduleEdge != null && moduleEdge.getNode() != null
                        && moduleName.equals(moduleEdge.getNode().getName())
                        && providerName.equals(moduleEdge.getNode().getProvider()))
                .forEach(moduleEdge -> {
                    moduleEdge.getNode().getVersion().getEdges().forEach(versionEdge -> {
                        definitionVersions.add(versionEdge.getNode().getVersion());
                        count.getAndIncrement();
                    });
                });
        log.info("Found {} versions for module {}/{}", count.get(), moduleName, providerName);

        return definitionVersions;
    }

    private static final int MAX_VERSION_CHANGES = 3;

    /** The version points at other code than the archive that was asked for. */
    private static class VersionChangedException extends RuntimeException {
    }

    @Override
    public ModuleArchive getModuleArchive(String organizationName, String moduleName, String providerName, String version) {
        if (!isValid(organizationName, moduleName, providerName, version)) {
            throw new IllegalArgumentException("Invalid module path parameters");
        }
        Cache archives = cacheManager.getCache(CacheConfig.MODULE_VERSION_PATH_CACHE);
        for (int attempt = 0; attempt < MAX_VERSION_CHANGES; attempt++) {
            VersionRow row = cachedVersion(organizationName, moduleName, providerName, version);
            if (row == null || row.removed()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Module version not found: " + version);
            }
            // The status is part of the key: a deprecated version that lost its tag is served an earlier archive,
            // so the same path must not be reused once the version is active again (its tag must resolve or fail).
            // The generation is part of it too: a change hint for this module invalidates the archive like the row.
            Object key = registryCacheKeys.moduleKey(organizationName, moduleName, providerName, row.status(), row.archiveKey());
            ModuleArchive cached = archives.get(key, ModuleArchive.class);
            if (cached != null) {
                // A deleted version or a missing object invalidates even a cached path.
                if (storageService.moduleExists(organizationName, moduleName, providerName, cached.key())) {
                    return cached;
                }
                archives.evict(key);
            }
            try {
                // Coalesces concurrent misses for the same archive into a single resolution - without it, a burst
                // of `terraform init` calls would each repeat the Terrakube API/VCS calls and the clone.
                return archives.get(key, () -> packArchive(organizationName, moduleName, providerName, row));
            } catch (Cache.ValueRetrievalException e) {
                if (e.getCause() instanceof VersionChangedException) {
                    log.info("Version {} of module {}/{} changed while its archive was resolved", version, moduleName, providerName);
                    continue;
                }
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
        }
        throw new StorageUnavailableException("Version " + version + " of module " + moduleName + " keeps changing", null);
    }

    // Check the version again after storing the archive. A concurrent refresh may have changed what to serve.
    private ModuleArchive packArchive(String organizationName, String moduleName, String providerName, VersionRow row) {
        requireUnchanged(organizationName, moduleName, providerName, row);
        ModuleArchive archive;
        try {
            archive = storeArchive(organizationName, moduleName, providerName, row);
        } catch (RuntimeException e) {
            // Deletion runs asynchronously. An old ZIP can still exist after a move or a row replacement.
            boolean deprecated = "deprecated".equals(row.status());
            VersionRow current = requireUnchanged(organizationName, moduleName, providerName, row,
                    deprecated ? SEARCH_LEGACY_ARCHIVE : SEARCH_MODULE_VERSION);
            if (!deprecated || !current.matchesLegacyArchive(organizationName, moduleName, providerName)
                    || !storageService.moduleExists(organizationName, moduleName, providerName, row.version())) {
                throw e;
            }
            log.warn("Serving the pre-upgrade archive of deprecated version {} of module {}/{}", row.version(),
                    moduleName, providerName);
            String downloadUrl = storageService.searchModule(organizationName, moduleName, providerName,
                    new ModuleVersionDownload(null, row.version(), row.gitTag(), null, null, null, null, row.folder()));
            archive = new ModuleArchive(downloadUrl, row.version());
        }
        requireUnchanged(organizationName, moduleName, providerName, row);
        return archive;
    }

    private void requireUnchanged(String organizationName, String moduleName, String providerName, VersionRow row) {
        requireUnchanged(organizationName, moduleName, providerName, row, SEARCH_MODULE_VERSION);
    }

    private VersionRow requireUnchanged(String organizationName, String moduleName, String providerName,
                                        VersionRow row, String query) {
        VersionRow current = loadVersion(organizationName, moduleName, providerName, row.version(), query);
        if (current == null || current.removed() || !current.archiveKey().equals(row.archiveKey())
                || !Objects.equals(current.status(), row.status())
                || !Objects.equals(current.gitTag(), row.gitTag())) {
            throw new VersionChangedException();
        }
        return current;
    }

    private ModuleArchive storeArchive(String organizationName, String moduleName, String providerName, VersionRow row) {
        String organizationId = commonSearchService.getOrganizationId(organizationName);
        if (organizationId == null || organizationId.isBlank()) {
            throw new IllegalStateException("Organization not found: " + organizationName);
        }
        Module module = terrakubeClient.getModuleByNameAndProvider(organizationId, moduleName, providerName).getData()
                .get(0);
        String moduleSource = module.getAttributes().getSource();
        String vcsType = "PUBLIC";
        String accessToken = null;
        String vcsConnectionType = null;
        String tagPrefix = module.getAttributes().getTagPrefix();

        if (module.getRelationships().getVcs().getData() != null) {
            if (registryVcsClient == null) {
                throw new IllegalStateException("RegistryVcsClient is not configured");
            }
            RegistryVcsClient.VcsData vcsData = getVcsInformation(organizationId,
                    module.getRelationships().getVcs().getData().getId());
            if (vcsData == null || vcsData.attributes() == null) {
                throw new IllegalStateException("VCS connection details not found for module");
            }
            RegistryVcsClient.VcsAttributes vcsAttributes = vcsData.attributes();
            if (!VcsGitSourceValidator.isAllowedGitSource(
                    vcsAttributes.vcsType(), vcsAttributes.endpoint(), vcsAttributes.apiUrl(), moduleSource)) {
                throw new InvalidModuleSourceException(
                        "Module source URL is not allowed for VCS connection host ("
                                + String.join(", ", VcsGitSourceValidator.allowedGitHosts(
                                        vcsAttributes.vcsType(), vcsAttributes.endpoint(), vcsAttributes.apiUrl()))
                                + ")");
            }
            vcsType = vcsAttributes.vcsType();
            vcsConnectionType = vcsAttributes.connectionType();
            accessToken = getAccessToken(vcsAttributes, moduleSource);
        }

        if (module.getRelationships().getSsh().getData() != null) {
            Ssh sshInformation = getSshInformation(organizationId,
                    module.getRelationships().getSsh().getData().getId());
            vcsType = "SSH~" + sshInformation.getAttributes().getSshType();
            accessToken = sshInformation.getAttributes().getPrivateKey();
        }

        ModuleVersionDownload download = new ModuleVersionDownload(moduleSource, row.version(), row.gitTag(), vcsType,
                vcsConnectionType, accessToken, tagPrefix, row.folder(),
                ModuleArchivePath.isCommit(row.commit()) ? row.commit() : null, row.archiveKey());
        String downloadUrl = storageService.searchModule(organizationName, moduleName, providerName, download);

        log.info("Registry Path: {} (resolved git tag: {}, commit: {})", downloadUrl, row.gitTag(), row.commit());
        return new ModuleArchive(downloadUrl, row.archiveKey());
    }

    // Downloads not yet written to the API, per module. A download only adds to this map; flushDownloadCounts writes
    // each module's total with one GET and one PATCH, instead of one of each per download.
    // Counts live in memory, so a SIGKILL loses up to one interval, and two replicas flushing the same module at once
    // can overwrite each other's PATCH (read-modify-write), losing up to one interval of one replica's counts. Fine
    // for a display counter; an atomic increment in the API would remove the second loss.
    private final Map<ModuleKey, Long> pendingDownloadCounts = new ConcurrentHashMap<>();
    private static final long SHUTDOWN_FLUSH_MILLIS = 10_000;

    private record ModuleKey(String organization, String module, String provider) {
    }

    @Override
    public void updateModuleDownloadCount(String organizationName, String moduleName, String providerName) {
        pendingDownloadCounts.merge(new ModuleKey(organizationName, moduleName, providerName), 1L, Long::sum);
    }

    @Scheduled(fixedDelayString = "${io.terrakube.registry.download-count.flush-interval-seconds:30}",
            initialDelayString = "${io.terrakube.registry.download-count.flush-interval-seconds:30}",
            timeUnit = TimeUnit.SECONDS)
    public void flushDownloadCounts() {
        flushDownloadCounts(Long.MAX_VALUE);
    }

    // Also runs on graceful shutdown, so a rolling deploy does not drop the last interval's downloads. Bounded, so
    // an unreachable API delays shutdown by SHUTDOWN_FLUSH_MILLIS plus at most one client timeout, not one per module.
    @PreDestroy
    public void flushDownloadCountsOnShutdown() {
        flushDownloadCounts(System.currentTimeMillis() + SHUTDOWN_FLUSH_MILLIS);
        if (!pendingDownloadCounts.isEmpty()) {
            log.warn("Dropping {} downloads of {} module(s): not written to the API before shutdown",
                    pendingDownloadCounts.values().stream().mapToLong(Long::longValue).sum(), pendingDownloadCounts.size());
        }
    }

    /** Writes pending counts until deadline (epoch millis); modules not reached stay pending. */
    void flushDownloadCounts(long deadline) {
        for (ModuleKey key : pendingDownloadCounts.keySet()) {
            if (System.currentTimeMillis() >= deadline) {
                return;
            }
            Long delta = pendingDownloadCounts.remove(key);
            if (delta == null) {
                continue;
            }
            try {
                addDownloads(key, delta);
            } catch (Exception e) {
                // Kept for the next run: the API may be restarting.
                pendingDownloadCounts.merge(key, delta, Long::sum);
                log.warn("Could not update download count for {}/{}/{}, retrying next run: {}",
                        key.organization(), key.module(), key.provider(), e.getMessage());
            }
        }
    }

    private void addDownloads(ModuleKey key, long delta) {
        String organizationId = commonSearchService.getOrganizationId(key.organization());
        List<Module> modules = organizationId == null ? null
                : terrakubeClient.getModuleByNameAndProvider(organizationId, key.module(), key.provider()).getData();
        if (modules == null || modules.isEmpty()) {
            // Deleted since it was downloaded; retrying would never succeed.
            log.warn("Dropping {} downloads of {}/{}/{}: module not found", delta,
                    key.organization(), key.module(), key.provider());
            return;
        }
        Module module = modules.get(0);
        // The GET includes protected relationships. A counter flush must never write them back.
        ModuleAttributes moduleAttributes = new ModuleAttributes();
        moduleAttributes.setDownloadQuantity(module.getAttributes().getDownloadQuantity() + (int) delta);
        Module patch = new Module();
        patch.setType(module.getType());
        patch.setId(module.getId());
        patch.setAttributes(moduleAttributes);
        ModuleRequest moduleRequest = new ModuleRequest();
        moduleRequest.setData(patch);

        terrakubeClient.updateModule(moduleRequest, organizationId, module.getId());
    }

    private String getAccessToken(RegistryVcsClient.VcsAttributes vcs, String repository_source) {
        String token = vcs.accessToken();
        if (token == null && "STANDALONE".equals(vcs.connectionType())) {
            log.info("The VCS connection is on a standalone app, getting the GitHub App token");
            GitHubAppToken gitHubAppToken = getGitHubAppTokenInformation(vcs.clientId(), repository_source);
            if (gitHubAppToken == null || gitHubAppToken.getAttributes() == null) {
                log.warn("No GitHub App token found for VCS client id {} and repository source {}",
                        vcs.clientId(), repository_source);
                return null;
            }
            token = gitHubAppToken.getAttributes().getToken();
        }
        return token;
    }

    private RegistryVcsClient.VcsData getVcsInformation(String organizationId, String vcsId) {
        RegistryVcsClient.VcsResponse response = registryVcsClient.getVcsById(organizationId, vcsId);
        return response != null ? response.data() : null;
    }

    private Ssh getSshInformation(String organizationId, String sshId) {
        return terrakubeClient.getSshById(organizationId, sshId).getData();
    }

    private GitHubAppToken getGitHubAppTokenInformation(String vcsClientId, String repository_source) {
        URI uri;
        try {
            uri = URI.create(repository_source);
        } catch (IllegalArgumentException | NullPointerException e) {
            log.warn("Refusing GitHub App token lookup for invalid repository source {}", repository_source);
            return null;
        }
        String[] pathSegments = uri.getPath() == null ? new String[0] : uri.getPath().split("/");
        String owner = pathSegments.length > 1 ? pathSegments[1] : "";
        // Both values go into the API's RSQL filter; anything else could widen it to other owners' tokens.
        if (!GITHUB_OWNER_PATTERN.matcher(owner).matches()
                || vcsClientId == null || !GITHUB_APP_ID_PATTERN.matcher(vcsClientId).matches()) {
            log.warn("Refusing GitHub App token lookup for repository source {}: invalid owner or app id", repository_source);
            return null;
        }
        Response<List<GitHubAppToken>> response = terrakubeClient.getGitHubAppTokenByVcsIdAndOwner(owner, vcsClientId);
        List<GitHubAppToken> gitHubAppTokens = response != null ? response.getData() : null;
        if (gitHubAppTokens == null) {
            return null;
        }

        // Only a token minted for exactly this owner may be used for its repository.
        return gitHubAppTokens.stream()
                .filter(token -> token.getAttributes() != null && owner.equalsIgnoreCase(token.getAttributes().getOwner()))
                .findFirst()
                .orElse(null);
    }
}
