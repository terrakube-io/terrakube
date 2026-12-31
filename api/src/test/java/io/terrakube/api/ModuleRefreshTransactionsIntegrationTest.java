package io.terrakube.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import jakarta.persistence.EntityManager;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectIdRef;
import org.eclipse.jgit.lib.Ref;
import org.hibernate.Session;
import org.hibernate.SessionEventListener;
import org.junit.jupiter.api.Test;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.terrakube.api.plugin.scheduler.module.ModuleLatestVersion;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.module.ModuleVersionNormalizer.NormalizedVersion;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.common.storage.ModuleArchivePath;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

class ModuleRefreshTransactionsIntegrationTest extends ServerApplicationTests {

    private static final UUID DEMO_ORGANIZATION_ID = UUID.fromString("f5365c9e-bc11-4781-b649-45a281ccdd4a");

    @Autowired
    ModuleRefreshTransactions transactions;

    @Autowired
    ModuleLatestVersion moduleLatestVersion;

    @Autowired
    ModuleRepository moduleRepository;

    @Autowired
    ModuleVersionRepository moduleVersionRepository;

    @Autowired
    PlatformTransactionManager transactionManager;

    private static Date nowSeconds() {
        return Date.from(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    private static Date plusMinutes(Date date, long minutes) {
        return new Date(date.getTime() + minutes * 60_000L);
    }

    private Module seed(Organization organization, Date nextRefresh) {
        Module module = new Module();
        module.setName("refresh-" + UUID.randomUUID().toString().substring(0, 8));
        module.setProvider("aws");
        module.setSource("https://git.example.test/acme/network.git");
        module.setOrganization(organization);
        module.setNextRefresh(nextRefresh);
        return moduleRepository.save(module);
    }

    private Module seed(Date nextRefresh) {
        return seed(organizationRepository.findById(DEMO_ORGANIZATION_ID).orElseThrow(), nextRefresh);
    }

    private Module reload(Module module) {
        return moduleRepository.findById(module.getId()).orElseThrow();
    }

    private static Map<String, NormalizedVersion> canonical(String... tags) {
        return Arrays.stream(tags).collect(Collectors.toMap(
                tag -> tag.substring(1), tag -> new NormalizedVersion(tag.substring(1), tag)));
    }

    private static Map<String, Ref> refs(String... tags) {
        return Arrays.stream(tags).collect(Collectors.toMap(tag -> tag,
                tag -> ref(tag, "0123456789abcdef0123456789abcdef01234567")));
    }

    private static Ref ref(String tag, String commit) {
        return new ObjectIdRef.PeeledNonTag(Ref.Storage.NETWORK, "refs/tags/" + tag, ObjectId.fromString(commit));
    }

    private static long secondsBetween(Date from, Date to) {
        return (to.getTime() - from.getTime()) / 1000;
    }

    @Test
    void secondClaimOfSameRowFails() {
        Module module = seed(null);
        Date now = nowSeconds();

        assertThat(transactions.claim(module.getId(), plusMinutes(now, 5), now)).isTrue();
        assertThat(transactions.claim(module.getId(), plusMinutes(now, 5), now)).isFalse();
        assertThat(reload(module).getNextRefresh().getTime()).isEqualTo(plusMinutes(now, 5).getTime());
    }

    @Test
    void staleWriterAfterLeaseReclaimWritesNothing() {
        Module module = seed(null);
        Date now = nowSeconds();
        Date staleLease = plusMinutes(now, 5);
        assertThat(transactions.claim(module.getId(), staleLease, now)).isTrue();
        // The first refresh outlives its lease and another tick claims the module again.
        Date later = plusMinutes(now, 6);
        Date currentLease = plusMinutes(later, 5);
        assertThat(transactions.claim(module.getId(), currentLease, later)).isTrue();

        transactions.recordSuccess(module.getId(), staleLease, canonical("v1.0.0"), refs("v1.0.0"));
        transactions.recordFailure(module.getId(), staleLease, "other: late");

        Module stored = reload(module);
        assertThat(stored.getNextRefresh().getTime()).isEqualTo(currentLease.getTime());
        assertThat(stored.getLastRefresh()).isNull();
        assertThat(stored.getRefreshRevision()).isZero();
        assertThat(stored.getLastRefreshError()).isNull();
        assertThat(moduleVersionRepository.findAllByModuleId(module.getId())).isEmpty();
    }

    @Test
    void nullNextRefreshIsOrderedFirst() {
        Date now = nowSeconds();
        Module overdue = seed(plusMinutes(now, -30));
        Module fresh = seed(null);

        List<UUID> due = moduleRepository.findDueIds(now, PageRequest.of(0, 1000));

        assertThat(due).contains(overdue.getId(), fresh.getId());
        assertThat(due.indexOf(fresh.getId())).isLessThan(due.indexOf(overdue.getId()));
        assertThat(moduleRepository.findAllById(due.subList(0, due.indexOf(fresh.getId()) + 1)))
                .allMatch(module -> module.getNextRefresh() == null);
    }

    @Test
    void notYetDueModulesAreNotSelectedOrClaimed() {
        Date now = nowSeconds();
        Module later = seed(plusMinutes(now, 10));

        assertThat(moduleRepository.findDueIds(now, PageRequest.of(0, 1000))).doesNotContain(later.getId());
        assertThat(transactions.claim(later.getId(), plusMinutes(now, 5), now)).isFalse();
    }

    @Test
    void disabledOrganizationModulesAreNeverDue() {
        Organization disabled = new Organization();
        disabled.setName("disabled-" + UUID.randomUUID().toString().substring(0, 8));
        disabled.setDisabled(true);
        disabled = organizationRepository.save(disabled);
        Module module = seed(disabled, null);

        assertThat(moduleRepository.findDueIds(nowSeconds(), PageRequest.of(0, 1000))).doesNotContain(module.getId());
        assertThat(transactions.loadTarget(module.getId())).isNull();
    }

    @Test
    void failureRecordsErrorAndSuccessClearsIt() {
        Module module = seed(null);
        Date now = nowSeconds();
        Date lease = plusMinutes(now, 5);
        transactions.claim(module.getId(), lease, now);

        transactions.recordFailure(module.getId(), lease, "auth: https://git.example.test/acme/network.git: not authorized");

        Module failed = reload(module);
        assertThat(failed.getRefreshRevision()).isOne();
        assertThat(failed.getLastRefreshError()).isEqualTo("auth: https://git.example.test/acme/network.git: not authorized");
        assertThat(secondsBetween(failed.getLastRefresh(), failed.getNextRefresh())).isBetween(51 * 60L, 69 * 60L);

        Date retryAt = new Date(failed.getNextRefresh().getTime() + 1000);
        Date retryLease = plusMinutes(retryAt, 5);
        assertThat(transactions.claim(module.getId(), retryLease, retryAt)).isTrue();
        transactions.recordSuccess(module.getId(), retryLease, canonical("v1.0.0"), refs("v1.0.0"));

        assertThat(reload(module).getLastRefreshError()).isNull();
        assertThat(reload(module).getRefreshRevision()).isEqualTo(2);
    }

    @Test
    void longErrorIsTruncated() {
        Module module = seed(null);
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);

        transactions.recordFailure(module.getId(), plusMinutes(now, 5), "other: " + "x".repeat(2000));

        assertThat(reload(module).getLastRefreshError()).hasSize(1024);
    }

    @Test
    void newVersionSetsLastTagDetectedAt() {
        Module module = seed(null);
        Date longAgo = Date.from(Instant.now().minus(200, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS));
        module.setLastTagDetectedAt(longAgo);
        module = moduleRepository.save(module);
        ModuleVersion existing = new ModuleVersion();
        existing.setModule(module);
        existing.setVersion("1.0.0");
        existing.setGitTag("v1.0.0");
        existing.setCommit("0123456789abcdef0123456789abcdef01234567");
        moduleVersionRepository.save(existing);

        // Nothing new: the tag age stays, so the module stays on the dormant interval.
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);
        transactions.recordSuccess(module.getId(), plusMinutes(now, 5), canonical("v1.0.0"), refs("v1.0.0"));
        Module unchanged = reload(module);
        assertThat(unchanged.getLastTagDetectedAt().getTime()).isEqualTo(longAgo.getTime());
        assertThat(secondsBetween(unchanged.getLastRefresh(), unchanged.getNextRefresh())).isBetween(306 * 60L, 414 * 60L);

        Date retryAt = new Date(unchanged.getNextRefresh().getTime() + 1000);
        transactions.claim(module.getId(), plusMinutes(retryAt, 5), retryAt);
        transactions.recordSuccess(module.getId(), plusMinutes(retryAt, 5), canonical("v1.0.0", "v1.1.0"),
                refs("v1.0.0", "v1.1.0"));

        Module tagged = reload(module);
        assertThat(tagged.getLastTagDetectedAt().getTime()).isEqualTo(tagged.getLastRefresh().getTime());
        assertThat(moduleVersionRepository.findAllByModuleId(module.getId())).extracting(ModuleVersion::getVersion)
                .containsExactlyInAnyOrder("1.0.0", "1.1.0");
    }

    private ModuleVersion seedVersion(Module module, String version, String gitTag) {
        return seedVersion(module, version, gitTag, VersionStatus.active, null);
    }

    private ModuleVersion seedVersion(Module module, String version, String gitTag, VersionStatus status,
            String deprecationMessage) {
        ModuleVersion moduleVersion = new ModuleVersion();
        moduleVersion.setModule(module);
        moduleVersion.setVersion(version);
        moduleVersion.setGitTag(gitTag);
        moduleVersion.setCommit("0123456789abcdef0123456789abcdef01234567");
        moduleVersion.setStatus(status);
        moduleVersion.setDeprecationMessage(deprecationMessage);
        return moduleVersionRepository.save(moduleVersion);
    }

    @Test
    void versionsOfDeletedTagsAreRemovedAndLatestVersionRecalculated() {
        Module module = seed(null);
        seedVersion(module, "1.0.0", "v1.0.0");
        seedVersion(module, "1.1.0", "v1.1.0");
        seedVersion(module, "2.0.0", null);
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);

        transactions.recordSuccess(module.getId(), plusMinutes(now, 5), canonical("v1.0.0"), refs("v1.0.0"));

        assertThat(moduleVersionRepository.findAllByModuleId(module.getId())).extracting(ModuleVersion::getVersion)
                .containsExactly("1.0.0");
        assertThat(reload(module).getLatestVersion()).isEqualTo("1.0.0");
    }

    @Test
    void versionIsKeptWhileItsTagOrCanonicalVersionStillExists() {
        Module module = seed(null);
        // Legacy row without git_tag whose raw tag is still in the repository.
        seedVersion(module, "v0.9.0", null);
        // Tag recreated as 1.0.0 on another commit after v1.0.0 was deleted: the canonical version is unchanged.
        seedVersion(module, "1.0.0", "v1.0.0");
        Map<String, Ref> tags = new HashMap<>(refs("v0.9.0"));
        tags.put("1.0.0", ref("1.0.0", "fedcba9876543210fedcba9876543210fedcba98"));
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);

        transactions.recordSuccess(module.getId(), plusMinutes(now, 5),
                Map.of("1.0.0", new NormalizedVersion("1.0.0", "1.0.0")), tags);

        assertThat(moduleVersionRepository.findAllByModuleId(module.getId()))
                .extracting(ModuleVersion::getVersion, ModuleVersion::getGitTag, ModuleVersion::getCommit)
                .containsExactlyInAnyOrder(
                        tuple("v0.9.0", null, "0123456789abcdef0123456789abcdef01234567"),
                        tuple("1.0.0", "1.0.0", "fedcba9876543210fedcba9876543210fedcba98"));
    }

    @Test
    void deprecatedAndRemovedVersionsAreKeptWhenTheirTagIsDeleted() {
        Module module = seed(null);
        seedVersion(module, "1.0.0", "v1.0.0");
        seedVersion(module, "0.9.0", "v0.9.0", VersionStatus.deprecated, "Upgrade to 1.0.0");
        seedVersion(module, "0.8.0", "v0.8.0", VersionStatus.removed, "Removed, use 1.0.0");
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);

        transactions.recordSuccess(module.getId(), plusMinutes(now, 5), canonical("v1.0.0"), refs("v1.0.0"));

        assertThat(moduleVersionRepository.findAllByModuleId(module.getId()))
                .extracting(ModuleVersion::getVersion, ModuleVersion::getStatus, ModuleVersion::getDeprecationMessage)
                .containsExactlyInAnyOrder(
                        tuple("1.0.0", VersionStatus.active, null),
                        tuple("0.9.0", VersionStatus.deprecated, "Upgrade to 1.0.0"),
                        tuple("0.8.0", VersionStatus.removed, "Removed, use 1.0.0"));
    }

    private static Path archive(Module module, String version) {
        // Where the registry's LocalStorageServiceImpl stores it.
        return Path.of(System.getProperty("user.home"), ".terraform-spring-boot/local/modules",
                module.getOrganization().getName(), module.getName(), module.getProvider(), version, "module.zip");
    }

    private static Path storeArchive(Module module, String version) throws IOException {
        Files.createDirectories(archive(module, version).getParent());
        return Files.writeString(archive(module, version), "zip");
    }

    /** The archive of a commit, where the registry stores it now. */
    private static Path archive(Module module, ModuleVersion row, String commit) {
        return archive(module, ModuleArchivePath.of(row.getVersion(), row.getId().toString(), commit, null));
    }

    private static void storeArchive(Module module, ModuleVersion row, String commit) throws IOException {
        storeArchive(module, ModuleArchivePath.of(row.getVersion(), row.getId().toString(), commit, null));
    }

    private List<JobKey> storageJobs(Module module) throws SchedulerException {
        List<JobKey> keys = new ArrayList<>();
        for (JobKey key : scheduler.getJobKeys(GroupMatcher.anyJobGroup())) {
            JobDetail job = scheduler.getJobDetail(key);
            if (job != null && module.getName().equals(job.getJobDataMap().get("versionModule"))) {
                keys.add(key);
            }
        }
        return keys;
    }

    private void refresh(Module module, Map<String, NormalizedVersion> versions, Map<String, Ref> tags) {
        Date now = nowSeconds();
        transactions.claim(module.getId(), plusMinutes(now, 5), now);
        transactions.recordSuccess(module.getId(), plusMinutes(now, 5), versions, tags);
    }

    @Test
    void archivesOfDeletedAndMovedTagsAreDeletedAfterTheCommit() throws Exception {
        Module module = seed(null);
        String oldCommit = "0123456789abcdef0123456789abcdef01234567";
        String newCommit = "fedcba9876543210fedcba9876543210fedcba98";
        ModuleVersion same = seedVersion(module, "1.0.0", "v1.0.0");
        ModuleVersion moved = seedVersion(module, "1.1.0", "v1.1.0");
        ModuleVersion beta = seedVersion(module, "1.1.0-beta", "v1.1.0-beta");
        ModuleVersion renamed = seedVersion(module, "1.2.0", "1.2.0");
        ModuleVersion deleted = seedVersion(module, "1.3.0", "v1.3.0");
        ModuleVersion deprecated = seedVersion(module, "0.9.0", "v0.9.0", VersionStatus.deprecated, "Tag is gone");
        ModuleVersion deprecatedMoved = seedVersion(module, "0.8.0", "v0.8.0", VersionStatus.deprecated, "Tag has moved");
        List<ModuleVersion> rows = List.of(same, moved, beta, renamed, deleted, deprecated, deprecatedMoved);
        for (ModuleVersion row : rows) {
            storeArchive(module, row, oldCommit);
        }
        // A replica that already saw the refresh can store the new archive before the job runs.
        storeArchive(module, moved, newCommit);
        // Earlier releases stored one archive for each version.
        for (String version : List.of("1.0.0", "1.1.0", "1.1.0-beta", "1.2.0", "1.3.0", "0.9.0", "0.8.0")) {
            storeArchive(module, version);
        }
        String[] tags = {"v1.0.0", "v1.1.0", "v1.1.0-beta", "v1.2.0", "v1.4.0", "v0.8.0"};
        Map<String, Ref> refs = new HashMap<>(refs(tags));
        refs.put("v1.1.0", ref("v1.1.0", newCommit));
        refs.put("v0.8.0", ref("v0.8.0", newCommit));

        pauseScheduler();
        try {
            refresh(module, canonical(tags), refs);
            assertThat(storageJobs(module)).hasSize(3);
            assertThat(archive(module, moved, oldCommit)).exists();
            Module firstImport = seed(null);
            refresh(firstImport, canonical(tags), refs);
            assertThat(storageJobs(firstImport)).isEmpty();
        } finally {
            resumeScheduler();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> storageJobs(module).isEmpty());
        assertThat(archive(module, "1.1.0")).doesNotExist();
        assertThat(archive(module, "1.3.0")).doesNotExist();
        assertThat(archive(module, "0.8.0")).doesNotExist();
        assertThat(archive(module, "1.0.0")).exists();
        assertThat(archive(module, "1.1.0-beta")).exists();
        // Its tag has another name but the same commit.
        assertThat(archive(module, "1.2.0")).exists();
        // Nothing could package this one again.
        assertThat(archive(module, "0.9.0")).exists();
        assertThat(rows).filteredOn(row -> Files.exists(archive(module, row, oldCommit)))
                .containsExactlyInAnyOrder(same, beta, renamed, deprecated);
        assertThat(archive(module, moved, newCommit)).exists();
    }

    @Test
    void aRolledBackRefreshDeletesNoArchive() throws Exception {
        Module module = seed(null);
        seedVersion(module, "1.0.0", "v1.0.0");
        storeArchive(module, "1.0.0");

        pauseScheduler();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                refresh(module, canonical("v2.0.0"), refs("v2.0.0"));
                try {
                    assertThat(storageJobs(module)).isNotEmpty();
                } catch (SchedulerException e) {
                    throw new IllegalStateException(e);
                }
                status.setRollbackOnly();
            });

            assertThat(storageJobs(module)).isEmpty();
            assertThat(moduleVersionRepository.findAllByModuleId(module.getId())).extracting(ModuleVersion::getVersion)
                    .containsExactly("1.0.0");
            assertThat(archive(module, "1.0.0")).exists();
        } finally {
            resumeScheduler();
        }
    }

    @Test
    void aFailedArchiveDeletionIsRetriedLaterAndLeavesNoJobBehind() throws Exception {
        Module module = seed(null);
        seedVersion(module, "1.0.0", "v1.0.0");
        // A directory that is not empty in place of the file cannot be deleted.
        Path blocker = Files.createDirectories(archive(module, "1.0.0").resolve("blocker"));

        refresh(module, canonical("v1.0.0"),
                Map.of("v1.0.0", ref("v1.0.0", "fedcba9876543210fedcba9876543210fedcba98")));

        JobKey job = storageJobs(module).get(0);
        await().atMost(Duration.ofSeconds(60)).until(() -> scheduler.getTriggersOfJob(job).get(0).getPreviousFireTime() != null
                && scheduler.getCurrentlyExecutingJobs().stream().noneMatch(run -> run.getJobDetail().getKey().equals(job)));
        Trigger trigger = scheduler.getTriggersOfJob(job).get(0);
        assertThat(trigger.getNextFireTime().getTime() - trigger.getPreviousFireTime().getTime())
                .isEqualTo(Duration.ofMinutes(10).toMillis());

        Files.delete(blocker);
        scheduler.rescheduleJob(trigger.getKey(), trigger.getTriggerBuilder().startNow().build());

        await().atMost(Duration.ofSeconds(60)).until(() -> !scheduler.checkExists(job));
        assertThat(archive(module, "1.0.0")).doesNotExist();
        assertThat(scheduler.checkExists(trigger.getKey())).isFalse();
    }

    @Test
    void successThatChangesLatestVersionKeepsTheComputedNextRefresh() {
        Module module = seed(null);
        Date now = nowSeconds();
        Date lease = plusMinutes(now, 5);
        transactions.claim(module.getId(), lease, now);

        // A new version also moves latest_version, which ModuleLatestVersion writes through a targeted UPDATE.
        transactions.recordSuccess(module.getId(), lease, canonical("v1.0.0"), refs("v1.0.0"));

        Module stored = reload(module);
        assertThat(stored.getLatestVersion()).isEqualTo("1.0.0");
        assertThat(stored.getNextRefresh().getTime()).isNotEqualTo(lease.getTime());
        // A tag was just detected, so the active interval (15 min) applies, moved by at most 15 %.
        assertThat(secondsBetween(stored.getLastRefresh(), stored.getNextRefresh())).isBetween(765L, 1035L);
        assertThat(stored.getNextRefresh().getTime() % 1000).isZero();
    }

    @Test
    void entityUpdateAfterClaimKeepsTheLease() {
        Module module = seed(null);
        Date now = nowSeconds();
        Date lease = plusMinutes(now, 5);
        TransactionTemplate request = new TransactionTemplate(transactionManager);
        TransactionTemplate poller = new TransactionTemplate(transactionManager);
        poller.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        // An update that loaded the module before the poller claimed it, like an API PATCH.
        request.executeWithoutResult(status -> {
            Module loaded = moduleRepository.findById(module.getId()).orElseThrow();
            poller.executeWithoutResult(claim -> assertThat(transactions.claim(module.getId(), lease, now)).isTrue());
            loaded.setDescription("changed while claimed");
        });

        Module stored = reload(module);
        assertThat(stored.getDescription()).isEqualTo("changed while claimed");
        assertThat(stored.getNextRefresh().getTime()).isEqualTo(lease.getTime());
    }

    @Test
    void refreshKeepsADescriptionEditedWhileItRuns() {
        Module seeded = seed(null);
        seeded.setDescription("original description");
        Module module = moduleRepository.save(seeded);

        // A module snapshot from before the edit, as held by ModuleVersionManageHook (it recalculates
        // POSTCOMMIT, outside a transaction) or by any caller with a stale snapshot. The refresh worker
        // itself holds no Module across ls-remote: loadTarget returns a ModuleRefreshTarget DTO, and
        // recordSuccess takes the row lock via markRefreshed before loading the Module.
        Module older = reload(module);

        // The API edits the description while the refresh runs its ls-remote.
        TransactionTemplate request = new TransactionTemplate(transactionManager);
        request.executeWithoutResult(edit -> moduleRepository.findById(module.getId()).orElseThrow()
                .setDescription("edited while refreshing"));

        // The recalculation then runs from the stale snapshot: latest_version moves through a targeted
        // UPDATE, never an entity save, so the description edit survives. In recordSuccess, not calling
        // save(module) also keeps refreshes from bumping updatedDate/updatedBy.
        ModuleVersion discovered = new ModuleVersion();
        discovered.setVersion("1.0.0");
        discovered.setStatus(VersionStatus.active);
        moduleLatestVersion.recalculate(older, List.of(discovered));

        Module stored = reload(module);
        assertThat(stored.getDescription()).isEqualTo("edited while refreshing");
        assertThat(stored.getLatestVersion()).isEqualTo("1.0.0");
    }

    @Test
    void markDueMakesTheModuleDueNow() {
        Date now = nowSeconds();
        Module module = seed(plusMinutes(now, 60));

        assertThat(transactions.markDue(module.getId(), DEMO_ORGANIZATION_ID)).hasValue(0);

        assertThat(reload(module).getNextRefresh()).isNull();
        assertThat(moduleRepository.findDueIds(now, PageRequest.of(0, 1000))).contains(module.getId());
    }

    @Test
    void syncReturnsTheLastCommittedRefreshAndInvalidatesAnEarlierLease() {
        Date now = nowSeconds();
        Module module = seed(null);
        Date lease = plusMinutes(now, 5);
        assertThat(transactions.claim(module.getId(), lease, now)).isTrue();
        transactions.recordSuccess(module.getId(), lease, canonical("v1.0.0"), refs("v1.0.0"));
        long completed = reload(module).getLastRefresh().getTime();

        assertThat(transactions.markDue(module.getId(), UUID.randomUUID())).isEmpty();
        assertThat(reload(module).getNextRefresh()).isNotNull();
        assertThat(transactions.markDue(module.getId(), DEMO_ORGANIZATION_ID)).hasValue(1);
        assertThat(transactions.claim(module.getId(), lease, now)).isTrue();
        assertThat(transactions.markDue(module.getId(), DEMO_ORGANIZATION_ID)).hasValue(1);
        transactions.recordFailure(module.getId(), lease, "late failure");
        Module queued = reload(module);
        assertThat(queued.getRefreshRevision()).isOne();
        assertThat(queued.getLastRefresh().getTime()).isEqualTo(completed);
        assertThat(queued.getLastRefreshError()).isNull();
        assertThat(queued.getNextRefresh()).isNull();
    }

    @Test
    void completionsAdvanceEvenWhenReplicaClocksRepeatOrGoBackwards() {
        Date now = nowSeconds();
        Date lease = plusMinutes(now, 5);
        Module module = seed(lease);
        UUID id = module.getId();
        transactions.recordSuccess(id, lease, Map.of(), Map.of());
        Date first = reload(module).getLastRefresh();

        // Pass the replica's clock directly to the guarded write, without racing the wall clock.
        TransactionTemplate writer = new TransactionTemplate(transactionManager);
        long revision = 1;
        for (Date completed : List.of(first, plusMinutes(first, -1))) {
            assertThat(transactions.markDue(id, DEMO_ORGANIZATION_ID)).hasValue(revision);
            assertThat(transactions.claim(id, lease, now)).isTrue();
            writer.executeWithoutResult(status -> assertThat(moduleRepository.recordFailure(
                    id, lease, plusMinutes(now, 60), completed, "same failure")).isOne());

            Module stored = reload(module);
            assertThat(stored.getLastRefresh().getTime()).isEqualTo(completed.getTime());
            revision++;
            assertThat(stored.getRefreshRevision()).isEqualTo(revision);
        }
    }

    @Test
    void rolledBackRefreshDoesNotAdvanceTheRevision() {
        Date lease = plusMinutes(nowSeconds(), 5);
        Module module = seed(lease);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            transactions.recordSuccess(module.getId(), lease, canonical("v1.0.0"), refs("v1.0.0"));
            assertThat(moduleRepository.refreshRevisionAtSync(module.getId())).isOne();
            status.setRollbackOnly();
        });

        Module stored = reload(module);
        assertThat(stored.getRefreshRevision()).isZero();
        assertThat(stored.getLastRefresh()).isNull();
        assertThat(moduleVersionRepository.findAllByModuleId(module.getId())).isEmpty();
    }

    @Test
    void releasedLeaseIsDueAgain() {
        Module module = seed(null);
        Date now = nowSeconds();
        Date lease = plusMinutes(now, 5);
        transactions.claim(module.getId(), lease, now);

        transactions.releaseLeases(List.of(module.getId()), lease);

        Module stored = reload(module);
        assertThat(stored.getRefreshRevision()).isZero();
        assertThat(stored.getNextRefresh().getTime()).isLessThanOrEqualTo(System.currentTimeMillis());
        assertThat(moduleRepository.findDueIds(nowSeconds(), PageRequest.of(0, 1000))).contains(module.getId());
    }

    private Module seedSource(String source, String tagPrefix, Date nextRefresh) {
        Module module = seed(nextRefresh);
        module.setSource(source);
        module.setTagPrefix(tagPrefix);
        return moduleRepository.save(module);
    }

    @Test
    void markDueBySourceMatchesTheNormalizedRepositoryUrl() {
        String repo = "https://github.com/acme/net-" + UUID.randomUUID().toString().substring(0, 8);
        Date later = plusMinutes(nowSeconds(), 60);
        Module plain = seedSource(repo + ".git", null, later);
        Module upperCase = seedSource(repo.toUpperCase().replace("HTTPS", "https"), null, later);
        Module withUser = seedSource(repo.replace("https://", "https://user@") + "/", null, later);
        Module other = seedSource(repo + "-other.git", null, later);

        assertThat(transactions.markDueBySource(repo, "v1.0.0")).isEqualTo(3);

        assertThat(reload(plain).getNextRefresh()).isNull();
        assertThat(reload(upperCase).getNextRefresh()).isNull();
        assertThat(reload(withUser).getNextRefresh()).isNull();
        assertThat(reload(other).getNextRefresh().getTime()).isEqualTo(later.getTime());
    }

    @Test
    @Transactional
    void webhookLookupsReadOnlyTheMatchingRepositoryInOneQuery(@Autowired EntityManager em) {
        String repo = "https://git.example.test/acme/" + UUID.randomUUID();
        Module match = seedSource(repo, null, null);
        match.setVcs(vcs(match.getOrganization(), VcsType.GITHUB));
        Module other = seedSource(repo + "-other", null, null);
        other.setVcs(vcs(other.getOrganization(), VcsType.GITHUB));
        em.flush();
        em.clear();

        // Count this transaction only. A job running in another session cannot change the result.
        var statements = new AtomicInteger();
        em.unwrap(Session.class).addEventListeners(new SessionEventListener() {
            @Override
            public void jdbcPrepareStatementStart() {
                statements.incrementAndGet();
            }
        });
        assertThat(transactions.markDueBySource(repo + "-missing", "v1.0.0")).isZero();
        assertThat(statements.getAndSet(0)).isOne();
        assertThat(moduleRepository.findTagTargets(RepoUrlNormalizer.lookupKey(repo)))
                .extracting(row -> row[0]).containsExactly(match.getId());
        assertThat(statements.getAndSet(0)).isOne();
        assertThat(transactions.findWebhookEligibleBySource(repo)).extracting(Module::getId).containsExactly(match.getId());
        assertThat(statements.get()).isOne();
        assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isEqualTo(3); // module, VCS and owner
    }

    @Test
    @Transactional
    void bothLookupsRejectADifferentRepositoryReturnedByTheIndex(@Autowired JdbcTemplate jdbc) {
        String source = "https://git.example.test/acme/" + UUID.randomUUID() + "/repo";
        Module other = seedSource(source.replace("/repo", "/répo"), null, plusMinutes(nowSeconds(), 60));
        other.setVcs(vcs(other.getOrganization(), VcsType.GITHUB));
        moduleRepository.saveAndFlush(other);
        // Simulate an index collision. The original repository must still match.
        String key = RepoUrlNormalizer.lookupKey(source);
        jdbc.update("UPDATE module SET normalized_source = ? WHERE id = ?", key, other.getId().toString());

        assertThat(moduleRepository.findTagTargets(key)).hasSize(1);
        assertThat(transactions.markDueBySource(source, "v1.0.0")).isZero();
        assertThat(transactions.findWebhookEligibleBySource(source)).isEmpty();
    }

    @Test
    void persistedTurkishWebhookUrlsStillFindTheBackfilledModule() {
        String base = "https://git.example.test/acme/" + UUID.randomUUID() + "/";
        Date later = plusMinutes(nowSeconds(), 60);
        // Previous Turkish lowercasing retained ".gıt" and collapsed the capital dotted I to i.
        Module suffix = seedSource(base + "infra.GIT", "release/", later);
        Module dotted = seedSource(base + "_git/İD.git", null, later);
        dotted.setVcs(vcs(dotted.getOrganization(), VcsType.GITHUB));
        moduleRepository.saveAndFlush(dotted);

        assertThat(transactions.markDueBySource(base + "infra.gıt", "Release/v1.0.0")).isZero();
        assertThat(transactions.markDueBySource(base + "infra.gıt", "release/v1.0.0")).isOne();
        assertThat(reload(suffix).getNextRefresh()).isNull();
        assertThat(transactions.findWebhookEligibleBySource(base + "id"))
                .extracting(Module::getId).containsExactly(dotted.getId());
        assertThat(transactions.markDueBySource(base + "id", "v1.0.0")).isOne();
        assertThat(reload(dotted).getNextRefresh()).isNull();
    }

    @Test
    void changingSourceMovesBothWebhookLookupsAndKeepsOnlyOneGitSuffix() {
        String repo = "https://git.example.test/acme/" + UUID.randomUUID();
        String moved = repo + ".git";
        Date later = plusMinutes(nowSeconds(), 60);
        Module module = seedSource(repo, null, later);
        module.setVcs(vcs(module.getOrganization(), VcsType.GITHUB));
        module.setSource(moved + ".git");
        moduleRepository.saveAndFlush(module);

        assertThat(transactions.findWebhookEligibleBySource(repo)).isEmpty();
        assertThat(transactions.markDueBySource(repo, "v1.0.0")).isZero();
        assertThat(reload(module).getNextRefresh().getTime()).isEqualTo(later.getTime());
        assertThat(transactions.findWebhookEligibleBySource(moved)).extracting(Module::getId)
                .containsExactly(module.getId());
        assertThat(transactions.markDueBySource(moved, "v1.0.0")).isOne();
    }

    @Test
    void webhookLookupsExcludeDisabledOrganizations() {
        Organization disabled = new Organization();
        disabled.setName("disabled-" + UUID.randomUUID().toString().substring(0, 8));
        disabled = organizationRepository.save(disabled);
        String repo = "https://git.example.test/acme/" + UUID.randomUUID();
        Module module = seed(disabled, plusMinutes(nowSeconds(), 60));
        module.setSource(repo);
        module.setVcs(vcs(disabled, VcsType.GITHUB));
        moduleRepository.saveAndFlush(module);
        disabled.setDisabled(true);
        organizationRepository.saveAndFlush(disabled);

        assertThat(transactions.markDueBySource(repo, "v1.0.0")).isZero();
        assertThat(transactions.findWebhookEligibleBySource(repo)).isEmpty();
    }

    @Test
    void markDueBySourceSkipsModulesWhoseTagPrefixDoesNotMatch() {
        String repo = "https://gitlab.com/acme/mono-" + UUID.randomUUID().toString().substring(0, 8);
        Date later = plusMinutes(nowSeconds(), 60);
        Module vpc = seedSource(repo, "vpc/", later);
        Module otherCase = seedSource(repo, "VPC/", later);
        Module eks = seedSource(repo, "eks/", later);
        Module noPrefix = seedSource(repo, "", later);

        transactions.markDueBySource(repo, "vpc/v1.4.0");

        assertThat(reload(vpc).getNextRefresh()).isNull();
        assertThat(reload(otherCase).getNextRefresh().getTime()).isEqualTo(later.getTime());
        assertThat(reload(noPrefix).getNextRefresh()).isNull();
        assertThat(reload(eks).getNextRefresh().getTime()).isEqualTo(later.getTime());
    }

    @Test
    void webhookEligibleModulesHaveAConnectionThatCanRegisterIt() {
        String repo = "https://github.com/acme/eligible-" + UUID.randomUUID().toString().substring(0, 8);
        Organization organization = organizationRepository.findById(DEMO_ORGANIZATION_ID).orElseThrow();
        Module github = seedSource(repo + ".git", null, null);
        github.setVcs(vcs(organization, VcsType.GITHUB));
        moduleRepository.save(github);
        Module pub = seedSource(repo, null, null);
        pub.setVcs(vcs(organization, VcsType.PUBLIC));
        moduleRepository.save(pub);
        seedSource(repo, null, null);

        assertThat(transactions.findWebhookEligibleBySource(repo)).extracting(Module::getId)
                .containsExactly(github.getId());
    }

    private Vcs vcs(Organization organization, VcsType type) {
        Vcs vcs = new Vcs();
        vcs.setName("module-webhook-" + type);
        vcs.setDescription("module webhook test");
        vcs.setVcsType(type);
        vcs.setOrganization(organization);
        return vcsRepository.saveAndFlush(vcs);
    }
}
