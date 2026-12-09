package io.terrakube.api.plugin.scheduler.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.impl.matchers.KeyMatcher;
import org.quartz.listeners.JobListenerSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the actual coalescing claim behind the Quartz-job redesign against
 * a real, JDBC-backed (cluster-safe) Quartz scheduler and a real Postgres
 * instance — the exact conditions production runs under. This is the direct
 * replacement for the deleted RepoWebhookConcurrencyTests (which exercised
 * the now-abandoned advisory-lock fix directly against
 * RepoWebhookService#getOrCreateRepoWebhook).
 *
 * <p>{@link RepoWebhookSyncSchedulerTest} already verifies the coalescing
 * contract against a mocked Scheduler; what that can't prove is that Quartz
 * itself actually serializes concurrent scheduleJob() calls under the same
 * key against a real JDBC job store rather than racing. N concurrent
 * scheduleSync() calls for the exact same repository URL must: (1) never
 * propagate an exception to the caller, and (2) result in exactly one
 * RepoWebhookSyncJob execution, or two when the run started while the calls
 * were still being made.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class RepoWebhookSyncCoalescingIntegrationTest {

    @MockitoBean
    private RedisTemplate<String, Object> redisTemplate;

    // Without this, ExecutorAvailabilityListener's @PostConstruct subscribe() forces the real
    // container to connect to Redis on context startup - there's no Redis available here.
    @MockitoBean
    private RedisMessageListenerContainer redisMessageListenerContainer;

    @Container
    private static final PostgreSQLContainer<?> postgreSQLContainer = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("terrakube")
            .withUsername("terrakube")
            .withPassword("terrakube");

    @DynamicPropertySource
    static void registerPostgreSQLProperties(DynamicPropertyRegistry registry) {
        registry.add("io.terrakube.api.plugin.datasource.type", () -> "POSTGRESQL");
        registry.add("io.terrakube.api.plugin.datasource.hostname", postgreSQLContainer::getHost);
        registry.add("io.terrakube.api.plugin.datasource.databasePort", () -> postgreSQLContainer.getMappedPort(5432).toString());
        registry.add("io.terrakube.api.plugin.datasource.databaseName", postgreSQLContainer::getDatabaseName);
        registry.add("io.terrakube.api.plugin.datasource.databaseUser", postgreSQLContainer::getUsername);
        registry.add("io.terrakube.api.plugin.datasource.databasePassword", postgreSQLContainer::getPassword);
        // Quartz's SchedulerFactoryBean registers its DataSource in a JVM-wide static
        // registry (org.quartz.utils.DBConnectionManager) keyed by scheduler instance
        // name, which otherwise defaults to the "schedulerFactoryBean" bean name shared
        // with the default (H2) test ApplicationContext. Without a distinct name here,
        // this context's registration clobbers that shared entry; when this context's
        // Postgres container is torn down afterwards, the default context's still-running
        // Quartz background threads are left pointing at a dead connection pool for the
        // rest of the test suite.
        registry.add("io.terrakube.api.plugin.scheduler.instanceName", () -> "repoWebhookSyncCoalescingIT");
    }

    @Autowired
    private RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    @Autowired
    private Scheduler scheduler;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void concurrentSchedulesForSameUrlCoalesceIntoOneExecution() throws Exception {
        String repositoryUrl = "https://github.com/owner/coalesce-test-" + System.nanoTime();
        JobKey jobKey = RepoWebhookSyncScheduler.jobKeyFor(repositoryUrl);
        int concurrency = 8;

        AtomicInteger executionCount = new AtomicInteger();
        CountDownLatch executed = new CountDownLatch(1);
        String listenerName = "coalescing-test-counter-" + jobKey.getName();
        scheduler.getListenerManager().addJobListener(new JobListenerSupport() {
            @Override
            public String getName() {
                return listenerName;
            }

            @Override
            public void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException) {
                executionCount.incrementAndGet();
                executed.countDown();
            }
        }, KeyMatcher.keyEquals(jobKey));

        // Hold the run until every caller is done: a caller that comes after the run has started
        // schedules another run on purpose (see sameUrlRequestedWhileTheSyncRunsRunsItAgain). Standby
        // does not stop a trigger the scheduler thread is already acquiring, so a loaded machine can
        // still start the run during the calls; the callers must then add one follow-up between them.
        scheduler.standby();
        try {
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch start = new CountDownLatch(1);
            List<AtomicReference<Throwable>> failures = IntStream.range(0, concurrency)
                    .mapToObj(i -> new AtomicReference<Throwable>())
                    .toList();

            for (int i = 0; i < concurrency; i++) {
                AtomicReference<Throwable> failure = failures.get(i);
                int workspaceIndex = i;
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        repoWebhookSyncScheduler.scheduleSync(repositoryUrl, "ws-" + workspaceIndex);
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

            assertThat(failures)
                    .as("no concurrent scheduleSync call should propagate an exception — ObjectAlreadyExistsException must be coalesced internally")
                    .allSatisfy(ref -> assertThat(ref.get()).isNull());

            scheduler.start();
            assertThat(executed.await(10, TimeUnit.SECONDS)).isTrue();
            // Give any incorrect duplicate execution a moment to show up before asserting.
            TimeUnit.MILLISECONDS.sleep(500);
            // Usually exactly one. A trigger that fired during the calls (see above) may already have
            // read the state, and the callers that saw it then add one follow-up between them.
            assertThat(executionCount.get())
                    .as("one RepoWebhookSyncJob execution, at most one more, should occur for %s despite %d concurrent scheduleSync calls",
                            repositoryUrl, concurrency)
                    .isBetween(1, 2);
        } finally {
            scheduler.start();
            scheduler.getListenerManager().removeJobListener(listenerName);
        }
    }

    @Test
    void sameUrlRequestedWhileTheSyncRunsRunsItAgain() throws Exception {
        // The running job may already have read the workspaces, so a request that comes in
        // now must not be dropped: it would leave, for example, an orphaned repo_webhook row.
        assertRequestsDuringARunAddOneMoreRun("rerun-test", repoWebhookSyncScheduler::scheduleSync);
    }

    @Test
    void syncsRequestedAfterCommitWhileTheSyncRunsRunItAgain() throws Exception {
        // The same through the after-commit path, each caller in a transaction of its own as from an
        // Elide hook. The job store must not write in a transaction the callers' races could abort.
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        assertRequestsDuringARunAddOneMoreRun("after-commit-rerun-test",
                (repositoryUrl, workspaceId) -> transaction.executeWithoutResult(
                        status -> repoWebhookSyncScheduler.scheduleSyncAfterCommit(repositoryUrl, workspaceId)));
    }

    @Test
    void syncRequestedInATransactionIsStoredOnceItCommits() throws Exception {
        String repositoryUrl = "https://github.com/owner/after-commit-test-" + System.nanoTime();
        JobKey jobKey = RepoWebhookSyncScheduler.jobKeyFor(repositoryUrl);

        scheduler.standby();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                repoWebhookSyncScheduler.scheduleSyncAfterCommit(repositoryUrl, "ws-1");
                assertThat(checkExists(jobKey)).as("stored before the commit").isFalse();
            });
            assertThat(scheduler.checkExists(jobKey)).as("stored after the commit").isTrue();
        } finally {
            scheduler.start();
        }
    }

    private boolean checkExists(JobKey jobKey) {
        try {
            return scheduler.checkExists(jobKey);
        } catch (SchedulerException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertRequestsDuringARunAddOneMoreRun(String name, BiConsumer<String, String> request)
            throws Exception {
        String repositoryUrl = "https://github.com/owner/" + name + "-" + System.nanoTime();
        JobKey jobKey = RepoWebhookSyncScheduler.jobKeyFor(repositoryUrl);

        CountDownLatch firstRunStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstRun = new CountDownLatch(1);
        CountDownLatch twoRuns = new CountDownLatch(2);
        AtomicInteger executionCount = new AtomicInteger();
        String listenerName = "rerun-test-" + jobKey.getName();
        scheduler.getListenerManager().addJobListener(new JobListenerSupport() {
            @Override
            public String getName() {
                return listenerName;
            }

            @Override
            public void jobToBeExecuted(JobExecutionContext context) {
                if (firstRunStarted.getCount() > 0) {
                    firstRunStarted.countDown();
                    try {
                        releaseFirstRun.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException) {
                executionCount.incrementAndGet();
                twoRuns.countDown();
            }
        }, KeyMatcher.keyEquals(jobKey));

        try {
            repoWebhookSyncScheduler.scheduleSync(repositoryUrl, "ws-1");
            assertThat(firstRunStarted.await(10, TimeUnit.SECONDS)).isTrue();

            // Concurrent callers all see the same running job, and between them add one follow-up.
            int concurrency = 8;
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            CountDownLatch start = new CountDownLatch(1);
            List<AtomicReference<Throwable>> failures = IntStream.range(0, concurrency)
                    .mapToObj(i -> new AtomicReference<Throwable>())
                    .toList();
            for (int i = 0; i < concurrency; i++) {
                AtomicReference<Throwable> failure = failures.get(i);
                int workspaceIndex = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        request.accept(repositoryUrl, "ws-during-" + workspaceIndex);
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
            assertThat(failures).allSatisfy(ref -> assertThat(ref.get()).isNull());
            releaseFirstRun.countDown();

            assertThat(twoRuns.await(10, TimeUnit.SECONDS))
                    .as("a sync requested while the job runs should run the job again after it")
                    .isTrue();
            // No third run may follow: the requests made during the run coalesce onto one more run.
            await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                    .until(() -> executionCount.get() == 2);
            assertThat(scheduler.checkExists(jobKey)).isFalse();
        } finally {
            releaseFirstRun.countDown();
            scheduler.getListenerManager().removeJobListener(listenerName);
        }
    }
}
