package io.terrakube.api.plugin.scheduler.module;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.eclipse.jgit.lib.Ref;
import org.hibernate.Hibernate;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.common.storage.ModuleArchivePath;

import lombok.extern.slf4j.Slf4j;

// A separate bean so ModuleRefreshPoller and ModuleRefreshWorker call these through a proxy and each
// write is its own transaction. Keeping them short is the point: ls-remote runs
// between loadTarget and the record* call with no transaction (and no pooled connection) held.
//
// Every date written to module is truncated to whole seconds: the result writes match the lease by
// equality, and MSSQL datetime does not keep milliseconds exactly.
@Slf4j
@Service
public class ModuleRefreshTransactions {

    static final int MAX_ERROR_LENGTH = 1024;
    // The connections whose shared repository webhook the API can register (RepoWebhookService).
    public static final Set<VcsType> WEBHOOK_VCS_TYPES =
            Set.of(VcsType.GITHUB, VcsType.GITLAB, VcsType.AZURE_DEVOPS, VcsType.AZURE_SP_MI, VcsType.BITBUCKET);
    // scheme://user:secret@host: JGit messages quote the remote URL, which can carry credentials.
    private static final Pattern URL_USER_INFO = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\\s]+@");

    private final RegistryChangeFeed registryChanges;
    private final ModuleRepository moduleRepository;
    private final ModuleVersionRepository moduleVersionRepository;
    private final ModuleLatestVersion moduleLatestVersion;
    private final ModuleRefreshProperties moduleRefreshProperties;
    private final Scheduler scheduler;

    ModuleRefreshTransactions(RegistryChangeFeed registryChanges, ModuleRepository moduleRepository,
            ModuleVersionRepository moduleVersionRepository, ModuleLatestVersion moduleLatestVersion,
            ModuleRefreshProperties moduleRefreshProperties, Scheduler scheduler) {
        this.registryChanges = registryChanges;
        this.moduleRepository = moduleRepository;
        this.moduleVersionRepository = moduleVersionRepository;
        this.moduleLatestVersion = moduleLatestVersion;
        this.moduleRefreshProperties = moduleRefreshProperties;
        this.scheduler = scheduler;
    }

    static String withoutUserInfo(String message) {
        return URL_USER_INFO.matcher(message).replaceAll("$1");
    }

    public static Date toSeconds(long epochMillis) {
        return new Date(epochMillis - Math.floorMod(epochMillis, 1000L));
    }

    @Transactional
    public boolean claim(UUID id, Date lease, Date now) {
        return moduleRepository.claim(id, lease, now) == 1;
    }

    @Transactional
    public void releaseLeases(List<UUID> ids, Date lease) {
        moduleRepository.releaseLeases(ids, lease, toSeconds(System.currentTimeMillis()));
    }

    @Transactional
    public OptionalLong markDue(UUID id, UUID organizationId) {
        // The update takes the module row lock and invalidates any old lease. A scheduled
        // refresh either finished before this write or can no longer publish its result.
        if (moduleRepository.markDue(id, organizationId) != 1) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(moduleRepository.refreshRevisionAtSync(id));
    }

    /** Makes the modules of a repository due after a webhook reported a new tag. */
    @Transactional
    public int markDueBySource(String normalizedSource, String tag) {
        List<UUID> ids = findIdsByNormalizedSource(normalizedSource, tag);
        if (ids.isEmpty()) {
            return 0;
        }
        int count = moduleRepository.markDueIds(ids);
        log.info("Tag {} of {} made {} module(s) due for a refresh", tag, normalizedSource, count);
        return count;
    }

    /**
     * Modules whose source is the repository normalizedSource (see RepoUrlNormalizer) and whose tag prefix,
     * if any, the tag starts with. Other tags never become versions of the module.
     */
    private List<UUID> findIdsByNormalizedSource(String normalizedSource, String tag) {
        if (normalizedSource == null) {
            return List.of();
        }
        // The digest narrows the candidates. Verify the URL and the case-sensitive tag prefix in Java.
        return moduleRepository.findTagTargets(RepoUrlNormalizer.lookupKey(normalizedSource)).stream()
                .filter(row -> RepoUrlNormalizer.matchesSource(normalizedSource, (String) row[1]))
                .filter(row -> row[2] == null || ((String) row[2]).isEmpty() || tag.startsWith((String) row[2]))
                .map(row -> (UUID) row[0])
                .toList();
    }

    public static boolean canRegisterWebhook(Module module) {
        return module.getVcs() != null
                && WEBHOOK_VCS_TYPES.contains(module.getVcs().getVcsType())
                && module.getOrganization() != null
                && module.getOrganization().getId() != null
                && module.getVcs().getOrganization() != null
                && module.getOrganization().getId().equals(module.getVcs().getOrganization().getId());
    }

    /**
     * Modules of the repository normalizedSource that need its webhook, when module webhooks are enabled. Runs
     * in the caller's transaction, which keeps using the returned entities.
     */
    public List<Module> findWebhookEligibleBySource(String normalizedSource) {
        if (normalizedSource == null) {
            return List.of();
        }
        return moduleRepository.findByNormalizedSourceAndVcsTypes(RepoUrlNormalizer.lookupKey(normalizedSource),
                WEBHOOK_VCS_TYPES).stream()
                .filter(ModuleRefreshTransactions::canRegisterWebhook)
                .filter(m -> RepoUrlNormalizer.matchesSource(normalizedSource, m.getSource()))
                .toList();
    }

    /** @return null when the module or its organization is gone, so there is nothing to refresh */
    @Transactional(readOnly = true)
    public ModuleRefreshTarget loadTarget(UUID id) {
        Module module = moduleRepository.findById(id).orElse(null);
        if (module == null || module.getOrganization() == null || module.getOrganization().isDisabled()) {
            return null;
        }
        // Read after this transaction has closed, so they must not stay lazy proxies.
        Hibernate.initialize(module.getVcs());
        if (module.getVcs() != null) {
            Hibernate.initialize(module.getVcs().getOrganization());
        }
        Hibernate.initialize(module.getSsh());
        if (module.getSsh() != null) {
            Hibernate.initialize(module.getSsh().getOrganization());
        }
        return new ModuleRefreshTarget(module.getId(), module.getName(), module.getOrganization().getId(),
                module.getOrganization().getName(), module.getSource(), module.getTagPrefix(), module.getVcs(),
                module.getSsh());
    }

    /**
     * Inserts the versions that are new, points known versions at their current tag, deletes active versions whose
     * tag is gone and schedules the next refresh. Writes nothing when the lease is no longer ours: the refresh
     * outlived it, or the module was synced or changed meanwhile and claimed again.
     */
    @Transactional
    public void recordSuccess(UUID id, Date lease, Map<String, ModuleVersionNormalizer.NormalizedVersion> canonicalVersions,
            Map<String, Ref> tags) {
        Date now = toSeconds(System.currentTimeMillis());
        if (moduleRepository.markRefreshed(id, lease, now) == 0) {
            log.warn("Discarding stale refresh result for module {} - it was claimed again before this refresh finished",
                    id);
            return;
        }
        Module module = moduleRepository.findById(id).orElse(null);
        if (module == null) {
            return;
        }

        List<ModuleVersion> currentVersions = Optional.ofNullable(moduleVersionRepository.findAllByModuleId(id))
                .orElse(List.of());
        Set<String> knownVersions = currentVersions.stream().map(ModuleVersion::getVersion).collect(Collectors.toSet());
        List<ModuleVersion> newVersions = new ArrayList<>();
        canonicalVersions.forEach((canonicalVersion, normalized) -> {
            if (knownVersions.contains(canonicalVersion)) {
                return;
            }
            Ref ref = tags.get(normalized.originalTag());
            if (ref == null || ref.getObjectId() == null) {
                log.warn("Skipping version {} (tag {}) for module {}: tag has no resolvable commit", canonicalVersion,
                        normalized.originalTag(), module.getName());
                return;
            }
            ModuleVersion moduleVersion = new ModuleVersion();
            moduleVersion.setVersion(canonicalVersion);
            moduleVersion.setGitTag(normalized.originalTag());
            moduleVersion.setCommit(ref.getObjectId().getName());
            moduleVersion.setModule(module);
            newVersions.add(moduleVersion);
            log.info("Adding new version {} (tag {}) to module {}", canonicalVersion, normalized.originalTag(),
                    module.getName());
        });

        // A known version whose tag was recreated under another name (v1.0.0 -> 1.0.0) or moved keeps its row,
        // pointed at the tag that exists now: the registry clones refs/tags/<git_tag> on an uncached download.
        List<ModuleVersion> retaggedVersions = new ArrayList<>();
        List<OutdatedArchives> outdatedArchives = new ArrayList<>();
        currentVersions.forEach(moduleVersion -> {
            // An immutable branch snapshot reserves its exact version even if a matching tag appears.
            if (moduleVersion.isPreview()) {
                return;
            }
            ModuleVersionNormalizer.NormalizedVersion normalized = canonicalVersions.get(moduleVersion.getVersion());
            Ref ref = normalized != null ? tags.get(normalized.originalTag()) : null;
            if (ref == null || ref.getObjectId() == null) {
                return;
            }
            String commit = ref.getObjectId().getName();
            if (normalized.originalTag().equals(moduleVersion.getGitTag()) && commit.equals(moduleVersion.getCommit())) {
                return;
            }
            log.info("Updating version {} of module {} from tag {} ({}) to tag {} ({})", moduleVersion.getVersion(),
                    module.getName(), moduleVersion.getGitTag(), moduleVersion.getCommit(), normalized.originalTag(), commit);
            // Another tag name on the same commit is the same code.
            if (!commit.equals(moduleVersion.getCommit())) {
                outdatedArchives.add(new OutdatedArchives(moduleVersion, ModuleArchivePath.ofCommit(
                        moduleVersion.getVersion(), moduleVersion.getId().toString(), moduleVersion.getCommit())));
            }
            moduleVersion.setGitTag(normalized.originalTag());
            moduleVersion.setCommit(commit);
            retaggedVersions.add(moduleVersion);
        });

        // Active versions whose tag was deleted from the repository. Deprecated and removed versions are kept with
        // their message, and a removed row also stops the version from being imported again.
        List<ModuleVersion> staleVersions = currentVersions.stream()
                .filter(moduleVersion -> !moduleVersion.isPreview())
                .filter(moduleVersion -> moduleVersion.getStatus() == VersionStatus.active)
                .filter(moduleVersion -> !canonicalVersions.containsKey(moduleVersion.getVersion()))
                .filter(moduleVersion -> !tags.containsKey(storedTag(moduleVersion)))
                .toList();

        List<ModuleVersion> allVersions = new ArrayList<>(currentVersions);
        if (!staleVersions.isEmpty()) {
            staleVersions.forEach(staleVersion -> log.info("Removing version {} (tag {}) from module {}: tag no longer exists",
                    staleVersion.getVersion(), storedTag(staleVersion), module.getName()));
            boolean noActiveVersionLeft = newVersions.isEmpty() && currentVersions.stream()
                    .filter(moduleVersion -> moduleVersion.getStatus() == VersionStatus.active)
                    .allMatch(staleVersions::contains);
            if (noActiveVersionLeft) {
                log.warn("Removing every active version of module {}: none of their tags exist in the repository anymore",
                        module.getName());
            }
            moduleVersionRepository.deleteAll(staleVersions);
            allVersions.removeAll(staleVersions);
            staleVersions.forEach(staleVersion -> outdatedArchives.add(new OutdatedArchives(staleVersion,
                    ModuleArchivePath.ofVersion(staleVersion.getVersion(), staleVersion.getId().toString()))));
        }
        if (!retaggedVersions.isEmpty()) {
            moduleVersionRepository.saveAll(retaggedVersions);
        }
        if (!newVersions.isEmpty()) {
            moduleVersionRepository.saveAll(newVersions).forEach(allVersions::add);
        }
        if (newVersions.isEmpty() && staleVersions.isEmpty() && retaggedVersions.isEmpty()) {
            log.info("No version changes found for module {}", module.getName());
        } else if (module.getOrganization() != null) {
            // One hint for this module, even when a refresh imported a large tag history.
            registryChanges.module(module.getOrganization().getName(), module.getName(), module.getProvider());
        }

        Date lastTagDetectedAt = newVersions.isEmpty() ? module.getLastTagDetectedAt() : now;
        moduleRepository.finishRefresh(id, moduleRefreshProperties.nextRefresh(now, lastTagDetectedAt, false,
                ThreadLocalRandom.current()::nextDouble), lastTagDetectedAt);
        moduleLatestVersion.recalculate(module, allVersions);
        outdatedArchives.forEach(outdated -> deleteArchivesAfterCommit(module, outdated));
    }

    /** The folder with the archives of a commit the version no longer has, or of a row that is gone. */
    private record OutdatedArchives(ModuleVersion row, String folder) {
    }

    // Quartz stores the job in this transaction: it runs only after the commit, and a rollback drops it.
    private void deleteArchivesAfterCommit(Module module, OutdatedArchives outdated) {
        String version = outdated.row().getVersion();
        // Not the keys of a whole-module job: during a rolling upgrade an older replica, which ignores the version,
        // would delete every version of the module.
        JobDetail job = JobBuilder.newJob(DeleteStorageCacheJob.class)
                .withIdentity(DeleteStorageCacheJob.JOB_PREFIX + UUID.randomUUID())
                .usingJobData("versionOrganization", module.getOrganization().getName())
                .usingJobData("versionModule", module.getName())
                .usingJobData("versionProvider", module.getProvider())
                .usingJobData("version", version)
                .usingJobData("versionId", outdated.row().getId().toString())
                .usingJobData("versionArchives", outdated.folder())
                .build();
        // Runs once; after a failure again every 10 minutes for 6 hours.
        Trigger trigger = TriggerBuilder.newTrigger()
                .withSchedule(SimpleScheduleBuilder.repeatMinutelyForTotalCount(37, 10))
                .build();
        try {
            scheduler.scheduleJob(job, trigger);
        } catch (SchedulerException e) {
            throw new IllegalStateException("Could not schedule the deletion of the archives of version " + version, e);
        }
    }

    // Legacy rows have no git_tag and stored the raw tag as version.
    private static String storedTag(ModuleVersion moduleVersion) {
        return moduleVersion.getGitTag() != null ? moduleVersion.getGitTag() : moduleVersion.getVersion();
    }

    @Transactional
    public void recordFailure(UUID id, Date lease, String error) {
        Date now = toSeconds(System.currentTimeMillis());
        String cleaned = withoutUserInfo(error);
        String message = cleaned.length() <= MAX_ERROR_LENGTH ? cleaned : cleaned.substring(0, MAX_ERROR_LENGTH);
        Date next = moduleRefreshProperties.nextRefresh(now, null, true, ThreadLocalRandom.current()::nextDouble);
        if (moduleRepository.recordFailure(id, lease, next, now, message) == 0) {
            log.warn("Discarding stale refresh failure for module {} - it was claimed again before this refresh finished",
                    id);
        }
    }
}
