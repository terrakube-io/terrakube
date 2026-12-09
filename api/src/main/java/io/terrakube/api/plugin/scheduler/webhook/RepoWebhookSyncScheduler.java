package io.terrakube.api.plugin.scheduler.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.JobPersistenceException;
import org.quartz.ObjectAlreadyExistsException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * Schedules {@link RepoWebhookSyncJob} to reconcile a repository's shared
 * GitHub webhook, keyed deterministically by a hash of the normalized
 * repository URL so concurrent triggers for the same repo coalesce onto a
 * single job execution instead of racing each other's database writes and
 * GitHub API calls.
 *
 * <p>The coalescing relies on Quartz's own job store locking (the same
 * cluster-safe, portable mechanism it uses internally to guarantee only one
 * node fires a given trigger): {@link Scheduler#scheduleJob} either
 * succeeds in creating the job under this key, or throws
 * {@link ObjectAlreadyExistsException} if another caller's job under that
 * same key is already present — nothing here reimplements locking.
 *
 * <p>A request only coalesces onto a run that has not started yet. Once the
 * job has fired it may already have read the workspaces, so a request that
 * arrives then adds a trigger that runs the job again after it finishes;
 * otherwise the last change to a repository could be left unreconciled, for
 * example an orphaned {@code repo_webhook} row that keeps its VCS connection
 * from being deleted.
 */
@Slf4j
@Service
public class RepoWebhookSyncScheduler {

    public static final String DATA_KEY_REPOSITORY_URL = "repositoryUrl";
    public static final String DATA_KEY_WORKSPACE_ID = "workspaceId";
    static final String JOB_GROUP = "repo-webhook-sync";

    // The job can finish between a failed create and the follow-up that tries to join it; each
    // attempt then starts over. Two attempts cover that, the third is a margin.
    private static final int MAX_ATTEMPTS = 3;

    private final Scheduler scheduler;

    private final PlatformTransactionManager transactionManager;

    public RepoWebhookSyncScheduler(Scheduler scheduler, PlatformTransactionManager transactionManager) {
        this.scheduler = scheduler;
        this.transactionManager = transactionManager;
    }

    /**
     * Requests a sync of the shared webhook for {@code normalizedRepositoryUrl}.
     * {@code workspaceId} seeds a brand-new {@code RepoWebhook} row's VCS
     * connection if one doesn't exist yet; the job re-derives every other
     * affected workspace itself, so this is only a hint, not a requirement
     * for correctness.
     *
     * <p>Call it once the change that needs the sync is committed, or use
     * {@link #scheduleSyncAfterCommit}: a run that starts earlier reads the
     * old state.
     */
    public void scheduleSync(String normalizedRepositoryUrl, String workspaceId) {
        JobKey jobKey = jobKeyFor(normalizedRepositoryUrl);

        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(DATA_KEY_REPOSITORY_URL, normalizedRepositoryUrl);
        jobDataMap.put(DATA_KEY_WORKSPACE_ID, workspaceId);

        JobDetail jobDetail = JobBuilder.newJob(RepoWebhookSyncJob.class)
                .withIdentity(jobKey)
                .usingJobData(jobDataMap)
                .storeDurably(false)
                .build();

        try {
            scheduleWithRetries(jobDetail, normalizedRepositoryUrl);
        } catch (SchedulerException e) {
            throw new IllegalStateException("Failed to schedule repo webhook sync for " + normalizedRepositoryUrl, e);
        }
    }

    private void scheduleWithRetries(JobDetail jobDetail, String normalizedRepositoryUrl) throws SchedulerException {
        JobPersistenceException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                if (scheduleOrJoin(jobDetail, normalizedRepositoryUrl, attempt == MAX_ATTEMPTS)) {
                    return;
                }
            } catch (JobPersistenceException e) {
                // The job store reads without a lock: while another caller is still storing the job
                // and its trigger, or a run is removing them, reading the trigger can fail. Like a job
                // that ended, this settles on the next attempt.
                lastFailure = e;
                log.debug("Could not join repo webhook sync job {} yet", jobDetail.getKey(), e);
            }
        }
        // The last attempt either schedules or throws, so lastFailure is its cause.
        log.warn("Could not schedule or join repo webhook sync for {} after {} attempts",
                normalizedRepositoryUrl, MAX_ATTEMPTS, lastFailure);
    }

    /**
     * Creates the sync job, or makes sure the one that exists runs after the
     * caller's change. Returns false when neither worked yet, so the caller
     * tries again, and throws JobPersistenceException when the existing job
     * could not be read or joined.
     */
    private boolean scheduleOrJoin(JobDetail jobDetail, String normalizedRepositoryUrl, boolean lastAttempt)
            throws SchedulerException {
        JobKey jobKey = jobDetail.getKey();
        Trigger trigger = TriggerBuilder.newTrigger()
                .forJob(jobDetail)
                .withIdentity(jobKey.getName(), jobKey.getGroup())
                .startNow()
                .build();
        try {
            scheduler.scheduleJob(jobDetail, trigger);
            log.info("Scheduled repo webhook sync job {} for {}", jobKey, normalizedRepositoryUrl);
            return true;
        } catch (JobPersistenceException e) {
            // ObjectAlreadyExistsException: another caller already scheduled the sync for
            // this exact URL. Quartz's own scheduleJob() pre-check that throws it is a
            // SELECT-then-INSERT that isn't atomic under real concurrent transactions, so
            // the loser of that race can instead see a raw unique-constraint violation on
            // the job store's primary key. jobKeyFor() is deterministic and this job is
            // only ever scheduled from here, so both mean the job exists already.
            log.debug("Repo webhook sync job {} already exists", jobKey, e);
        }
        return joinExistingSync(jobKey, normalizedRepositoryUrl, lastAttempt);
    }

    /**
     * Requests the sync once the current transaction commits, so that the job
     * reads the committed change, or right away when no transaction is active.
     * A failure after the commit is logged, since the change itself is already
     * saved.
     */
    public void scheduleSyncAfterCommit(String normalizedRepositoryUrl, String workspaceId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            scheduleSync(normalizedRepositoryUrl, workspaceId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    // The committed transaction's connection is still bound here, and the job store
                    // (JobStoreCMT) writes through whatever transaction is bound. Suspend it and run
                    // without one, like every other caller of scheduleSync: each Quartz write then
                    // commits on its own. In one shared transaction, the unique violation that loses a
                    // concurrent insert race would abort it on PostgreSQL, and the follow-up and the
                    // retries in the same transaction would all fail with 25P02.
                    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
                    transaction.executeWithoutResult(status -> scheduleSync(normalizedRepositoryUrl, workspaceId));
                } catch (RuntimeException e) {
                    log.error("Could not schedule repo webhook sync for {} after commit", normalizedRepositoryUrl, e);
                }
            }
        });
    }

    /**
     * Makes sure the existing job under {@code jobKey} runs after the caller's
     * change. Returns false when the job no longer exists, so the caller
     * schedules a new one, and throws JobPersistenceException when the job
     * could not be read, so the caller tries again.
     */
    private boolean joinExistingSync(JobKey jobKey, String normalizedRepositoryUrl, boolean lastAttempt)
            throws SchedulerException {
        List<? extends Trigger> triggers = scheduler.getTriggersOfJob(jobKey);
        if (triggers.isEmpty() && !lastAttempt) {
            // Usually the job ended a moment ago, or a concurrent caller stored it and has yet to store
            // its trigger: trying to create the job again settles both.
            return false;
        }
        for (Trigger trigger : triggers) {
            if (willStart(trigger)) {
                // A run that has not started yet reads the repository's workspaces when it starts,
                // after the caller's change: this is the coalescing, not an error.
                log.info("Repo webhook sync already scheduled for {}, skipping duplicate trigger",
                        normalizedRepositoryUrl);
                return true;
            }
        }
        // Every trigger has fired, so the job is running and may have read the workspaces before
        // the caller's change. Run it once more; @DisallowConcurrentExecution holds the new trigger
        // until the current run ends, and the job is kept while a trigger refers to it. A job still
        // without triggers on the last attempt was left without one (the process died between the two
        // inserts that store them), and the new trigger repairs it.
        //
        // Callers that see the same triggers name the same follow-up, so only one of them stores it;
        // the others get ObjectAlreadyExistsException and coalesce onto it on their next attempt.
        Trigger followUp = TriggerBuilder.newTrigger()
                .forJob(jobKey)
                .withIdentity(followUpName(jobKey, triggers), jobKey.getGroup())
                .startNow()
                .build();
        // Throws JobPersistenceException when the run ended and its job was removed in the meantime,
        // or when another caller stored this follow-up first.
        scheduler.scheduleJob(followUp);
        log.info("Repo webhook sync for {} is running, scheduled another run after it", normalizedRepositoryUrl);
        return true;
    }

    // The job's first trigger is named after the job; follow-ups add "-1", "-2", ... after the highest
    // number among its current triggers, so the name never clashes with a trigger that still exists.
    static String followUpName(JobKey jobKey, List<? extends Trigger> triggers) {
        String prefix = jobKey.getName() + "-";
        long highest = 0;
        for (Trigger trigger : triggers) {
            String name = trigger.getKey().getName();
            if (name.startsWith(prefix)) {
                try {
                    highest = Math.max(highest, Long.parseLong(name.substring(prefix.length())));
                } catch (NumberFormatException _) {
                    // Not a follow-up of this scheme; it cannot clash with the next number either.
                }
            }
        }
        return prefix + (highest + 1);
    }

    // A trigger that has not fired and is waiting, or held back by a running execution, starts a run
    // later. One left in ERROR or PAUSED never does, so a request must not rely on it.
    private boolean willStart(Trigger trigger) throws SchedulerException {
        if (trigger.getPreviousFireTime() != null) {
            return false;
        }
        Trigger.TriggerState state = scheduler.getTriggerState(trigger.getKey());
        return state == Trigger.TriggerState.NORMAL || state == Trigger.TriggerState.BLOCKED;
    }

    static JobKey jobKeyFor(String normalizedRepositoryUrl) {
        return new JobKey(sha256Hex(normalizedRepositoryUrl), JOB_GROUP);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
