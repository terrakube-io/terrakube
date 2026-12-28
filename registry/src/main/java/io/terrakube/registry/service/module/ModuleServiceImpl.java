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
import io.terrakube.common.vcs.VcsGitSourceValidator;
import io.terrakube.registry.configuration.CacheConfig;
import io.terrakube.registry.plugin.storage.StorageService;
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
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ModuleServiceImpl implements ModuleService {

    private static final Pattern GITHUB_OWNER_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,100}$");
    private static final Pattern GITHUB_APP_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    TerrakubeClient terrakubeClient;
    StorageService storageService;
    CommonSearchService commonSearchService;
    RegistryVcsClient registryVcsClient;
    CacheManager cacheManager;

    @Autowired
    public ModuleServiceImpl(TerrakubeClient terrakubeClient, StorageService storageService,
            CommonSearchService commonSearchService, RegistryVcsClient registryVcsClient, CacheManager cacheManager) {
        this.terrakubeClient = terrakubeClient;
        this.storageService = storageService;
        this.commonSearchService = commonSearchService;
        this.registryVcsClient = registryVcsClient;
        this.cacheManager = cacheManager;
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

    public static final String SEARCH_REMOVED_MODULE_VERSION = """
        query ($organizationFilter: String, $moduleFilter: String, $versionFilter: String) {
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
                      version(filter: $versionFilter) {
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

    // A denylist of removed versions rather than an allowlist of the cached version list: with several
    // replicas, a new version must be downloadable even where /versions is still cached without it.
    // Caches here use the default key of all parameters: names joined with '-' collided across
    // organizations, e.g. org "a-b" module "c" and org "a" module "b-c".
    @Cacheable(cacheNames = {CacheConfig.MODULE_VERSION_REMOVED_CACHE})
    @Override
    public boolean isVersionRemoved(String organizationName, String moduleName, String providerName, String version) {
        if (!RegistryPathValidator.isValidIdentifier(organizationName)
                || !RegistryPathValidator.isValidIdentifier(moduleName)
                || !RegistryPathValidator.isValidIdentifier(providerName)
                || !RegistryPathValidator.isValidVersion(version)) {
            return true;
        }
        GraphQLRequest query = new GraphQLRequest(SEARCH_REMOVED_MODULE_VERSION, Map.of(
                "organizationFilter", "name==" + organizationName,
                "moduleFilter", "name==" + moduleName + ";provider==" + providerName,
                "versionFilter", "version==" + version + ";status==removed"));
        var orgEdges = terrakubeClient.searchOrganizationModules(query).getData().getOrganization().getEdges().stream()
                .filter(edge -> edge != null && edge.getNode() != null && organizationName.equals(edge.getNode().getName()))
                .toList();
        if (orgEdges.size() != 1) {
            return false;
        }
        return orgEdges.get(0).getNode().getModule().getEdges().stream()
                .filter(modEdge -> modEdge != null && modEdge.getNode() != null
                        && moduleName.equals(modEdge.getNode().getName())
                        && providerName.equals(modEdge.getNode().getProvider()))
                .anyMatch(moduleEdge -> !moduleEdge.getNode().getVersion().getEdges().isEmpty());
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

    // sync = true coalesces concurrent cache misses for the same key into a single resolution -
    // without it, a burst of `terraform init` calls that all miss the cache at once would each
    // independently repeat the Terrakube API/VCS calls and the S3 HeadObject below.
    @Cacheable(cacheNames = {CacheConfig.MODULE_VERSION_PATH_CACHE}, sync = true)
    @Override
    public String getModuleVersionPath(String organizationName, String moduleName, String providerName, String version) {
        if (!RegistryPathValidator.isValidIdentifier(organizationName)
                || !RegistryPathValidator.isValidIdentifier(moduleName)
                || !RegistryPathValidator.isValidIdentifier(providerName)
                || !RegistryPathValidator.isValidVersion(version)) {
            throw new IllegalArgumentException("Invalid module path parameters");
        }
        String moduleVersionPath = "";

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
        String folder = module.getAttributes().getFolder();
        String tagPrefix = module.getAttributes().getTagPrefix();

        String gitTag = Optional.ofNullable(terrakubeClient.getAllVersionsByOrganizationIdAndModuleId(organizationId, module.getId()))
                .map(Response::getData)
                .orElseGet(Collections::emptyList)
                .stream()
                .filter(moduleVersion -> version.equals(moduleVersion.getAttributes().getVersion()))
                .findFirst()
                .map(moduleVersion -> moduleVersion.getAttributes().getGitTag())
                .orElse(null);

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

        ModuleVersionDownload download = new ModuleVersionDownload(moduleSource, version, gitTag, vcsType,
                vcsConnectionType, accessToken, tagPrefix, folder);
        moduleVersionPath = storageService.searchModule(organizationName, moduleName, providerName, download);

        log.info("Registry Path: {} (resolved git tag: {})", moduleVersionPath, gitTag);
        return moduleVersionPath;
    }

    @Override
    public void evictPathOfMissingArchive(String organizationName, String moduleName, String providerName, String version) {
        Cache paths = cacheManager.getCache(CacheConfig.MODULE_VERSION_PATH_CACHE);
        SimpleKey key = new SimpleKey(organizationName, moduleName, providerName, version);
        // Without a cached path there is nothing to drop, and an evict would undo a resolution that is still running.
        if (paths.get(key) != null && !storageService.moduleExists(organizationName, moduleName, providerName, version)) {
            paths.evict(key);
        }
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
        ModuleRequest moduleRequest = new ModuleRequest();
        ModuleAttributes moduleAttributes = new ModuleAttributes();
        moduleAttributes.setDownloadQuantity(module.getAttributes().getDownloadQuantity() + (int) delta);
        module.setAttributes(moduleAttributes);
        moduleRequest.setData(module);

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
