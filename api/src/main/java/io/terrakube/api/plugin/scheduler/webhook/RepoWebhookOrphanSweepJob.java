package io.terrakube.api.plugin.scheduler.webhook;

import java.util.HashSet;
import java.util.Set;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.RepoWebhookRepository;
import io.terrakube.api.repository.WorkspaceRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Requests a {@link RepoWebhookSyncJob} for every shared repository webhook that no workspace with a migrated
 * v2 webhook and no webhook-enabled module uses any more, so the sync deletes it. Such a {@code repo_webhook}
 * row keeps its VCS connection from being deleted, and nothing else would revisit it: it is left behind when
 * a sync was lost after its change committed, and by versions that dropped a sync requested while one ran or
 * did not sync on workspace deletion.
 *
 * <p>The sync job decides from the current state again, so a repository that gains a user in the meantime
 * keeps its webhook.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
public class RepoWebhookOrphanSweepJob implements Job {

    private final RepoWebhookRepository repoWebhookRepository;
    private final WorkspaceRepository workspaceRepository;
    private final ModuleRepository moduleRepository;
    private final ModuleRefreshProperties moduleRefreshProperties;
    private final RepoWebhookSyncScheduler repoWebhookSyncScheduler;

    public RepoWebhookOrphanSweepJob(RepoWebhookRepository repoWebhookRepository,
            WorkspaceRepository workspaceRepository, ModuleRepository moduleRepository,
            ModuleRefreshProperties moduleRefreshProperties, RepoWebhookSyncScheduler repoWebhookSyncScheduler) {
        this.repoWebhookRepository = repoWebhookRepository;
        this.workspaceRepository = workspaceRepository;
        this.moduleRepository = moduleRepository;
        this.moduleRefreshProperties = moduleRefreshProperties;
        this.repoWebhookSyncScheduler = repoWebhookSyncScheduler;
    }

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        Set<String> inUse = new HashSet<>();
        workspaceRepository.findAllWithMigratedWebhook()
                .forEach(workspace -> addNormalized(inUse, workspace.getSource()));
        if (moduleRefreshProperties.getWebhook().isEnabled()) {
            moduleRepository.findAllWithVcsTypeIn(ModuleRefreshTransactions.WEBHOOK_VCS_TYPES)
                    .forEach(module -> addNormalized(inUse, module.getSource()));
        }

        int requested = 0;
        for (String repositoryUrl : repoWebhookRepository.findAllRepositoryUrls()) {
            if (repositoryUrl == null || inUse.contains(repositoryUrl.toLowerCase())) {
                continue;
            }
            try {
                repoWebhookSyncScheduler.scheduleSync(repositoryUrl, null);
                requested++;
            } catch (RuntimeException e) {
                log.error("Could not request the sync of unused repo webhook {}", repositoryUrl, e);
            }
        }
        if (requested > 0) {
            log.info("Requested the sync of {} repo webhook(s) that no workspace or module uses", requested);
        }
    }

    private static void addNormalized(Set<String> urls, String source) {
        String normalized = RepoUrlNormalizer.normalize(source);
        if (normalized != null) {
            urls.add(normalized);
        }
    }
}
