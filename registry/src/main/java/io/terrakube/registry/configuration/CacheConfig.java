package io.terrakube.registry.configuration;

import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
public class CacheConfig {

    /** Version list of one module. Goes stale as soon as a new module version is released. */
    public static final String MODULE_VERSIONS_CACHE = "getAvailableVersions";

    /** Stored archive of one module version. The version's row and commit and the module folder are part of the key. */
    public static final String MODULE_VERSION_PATH_CACHE = "getModuleVersionPath";

    /**
     * Row, commit, status and folder of one module version. Short-lived: a removal or a moved tag has to take
     * effect quickly on every replica. A missing version is not cached, so a brand-new one never gets a 404.
     */
    public static final String MODULE_VERSION_CACHE = "getModuleVersion";

    /** The deprecation warning of one provider, sent with every /versions response. */
    public static final String PROVIDER_WARNINGS_CACHE = "getProviderWarnings";

    /** Parsed inputs/outputs/resources of one module archive (and submodule). Immutable per archive. */
    public static final String MODULE_DETAILS_CACHE = "getModuleDetails";

    /** Version list of one provider with its platforms. Short-lived so a new release shows up quickly. */
    public static final String PROVIDER_VERSIONS_CACHE = "getProviderVersions";

    /** Download details of one provider version, os and arch. */
    public static final String PROVIDER_FILE_CACHE = "getProviderFileInformation";

    /** Organization name to id, looked up on every authorized module request. */
    public static final String ORGANIZATION_ID_CACHE = "getOrganizationId";

    @Bean
    public CacheManager cacheManager(OpenRegistryProperties openRegistryProperties) {
        Duration versionsTtl = Duration.ofSeconds(openRegistryProperties.getModuleVersionsCacheTtlSeconds());
        log.info("Module registry cache: versions ttl {}", versionsTtl);

        // Naming the caches keeps the manager static: an unknown @Cacheable name then fails loudly.
        CaffeineCacheManager cacheManager = new CaffeineCacheManager(MODULE_VERSIONS_CACHE,
                MODULE_VERSION_PATH_CACHE, MODULE_VERSION_CACHE, PROVIDER_WARNINGS_CACHE, MODULE_DETAILS_CACHE,
                PROVIDER_VERSIONS_CACHE, PROVIDER_FILE_CACHE, ORGANIZATION_ID_CACHE);
        cacheManager.setCaffeine(Caffeine.newBuilder().recordStats()
                .expireAfterWrite(10, TimeUnit.MINUTES)
                .maximumSize(1000));

        // Only the version list needs a knob. The path cache has the commit in its key.
        cacheManager.registerCustomCache(MODULE_VERSIONS_CACHE, Caffeine.newBuilder().recordStats()
                .expireAfterWrite(versionsTtl)
                .maximumSize(1000)
                .build());
        cacheManager.registerCustomCache(MODULE_VERSION_CACHE, Caffeine.newBuilder().recordStats()
                .expireAfterWrite(30, TimeUnit.SECONDS)
                .maximumSize(10000)
                .build());
        Duration providerTtl = Duration.ofSeconds(openRegistryProperties.getProviderCacheTtlSeconds());
        // Warnings follow the versions they describe: a deprecation shows up as soon as the version list changes.
        for (String name : new String[]{PROVIDER_VERSIONS_CACHE, PROVIDER_FILE_CACHE, PROVIDER_WARNINGS_CACHE}) {
            cacheManager.registerCustomCache(name, Caffeine.newBuilder().recordStats()
                    .expireAfterWrite(providerTtl)
                    .maximumSize(1000)
                    .build());
        }
        cacheManager.registerCustomCache(ORGANIZATION_ID_CACHE, Caffeine.newBuilder().recordStats()
                .expireAfterWrite(60, TimeUnit.SECONDS)
                .maximumSize(1000)
                .build());
        return cacheManager;
    }
}
