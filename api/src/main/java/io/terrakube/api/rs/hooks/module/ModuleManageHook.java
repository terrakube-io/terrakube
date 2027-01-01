package io.terrakube.api.rs.hooks.module;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.scheduler.module.DeleteStorageCacheJob;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.webhook.RepoWebhookSyncScheduler;
import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

@AllArgsConstructor
@Slf4j
public class ModuleManageHook implements LifeCycleHook<Module> {

    private static final String VALID_REGISTRY_SYSTEM_PATTERN = "^[A-Za-z0-9]{1,64}$";

    Scheduler scheduler;
    GitHubTokenService gitHubTokenService;
    ModuleRepository moduleRepository;
    RepoWebhookSyncScheduler repoWebhookSyncScheduler;
    ModuleRefreshProperties moduleRefreshProperties;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase, Module module, RequestScope requestScope,
            Optional<ChangeSpec> optional) {
        log.info("ModuleManageHook {}/{}/{} phase {}", module.getOrganization().getName(), module.getName(), module.getProvider(), transactionPhase);
        switch (operation) {
            case CREATE:
                log.info("ModuleManageHook creation hook for {}/{}/{}", module.getOrganization().getName(),
                        module.getName(), module.getProvider());
                switch (transactionPhase) {
                    case PRECOMMIT:
                        validateRegistrySystem(module);
                        validateFolder(module);
                        validateModuleRelationships(module);
                        validateSource(module);
                        validateNoDuplicateModule(module);
                        checkAndCreateGitHubAppToken(module);
                        break;
                    case POSTCOMMIT:
                        if (usesWebhook(module)) {
                            scheduleWebhookSync(module.getSource());
                        }
                        break;
                    default:
                        break;
                }
                break;
            case UPDATE:
                // Bound on source, tagPrefix, vcs and ssh. Changes made after the flush (PRECOMMIT) are not
                // written, so the refresh reset runs before it.
                if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
                    module.setNextRefresh(null);
                    // A poller may have claimed or finished since Elide loaded a null nextRefresh.
                    // DynamicUpdate skips a null-to-null change, so reset the stored claim as well.
                    moduleRepository.markDueOnSourceChange(module.getId());
                    break;
                }
                // Bound on source and vcs: the webhook of the old and the new repository may change. The sync
                // job decides from the committed rows, so the module's eligibility is not checked here.
                if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
                    if (moduleRefreshProperties.getWebhook().isEnabled()) {
                        scheduleWebhookSync(module.getSource());
                        optional.filter(change -> "source".equals(change.getFieldName()))
                                .map(change -> (String) change.getOriginal())
                                .ifPresent(this::scheduleWebhookSync);
                    }
                    break;
                }
                validateRegistrySystem(module);
                validateFolder(module);
                validateModuleRelationships(module);
                validateSource(module);
                validateNoDuplicateModule(module);
                break;
            case DELETE:
                // POSTCOMMIT: the module row is gone, so the sync job can drop a webhook nothing uses any more.
                if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
                    if (usesWebhook(module)) {
                        scheduleWebhookSync(module.getSource());
                    }
                    break;
                }
                try {
                    log.warn("ModuleManageHook Delete Storage for {}/{}/{}", module.getOrganization().getName(),
                            module.getName(), module.getProvider());
                    JobDataMap jobDataMap = new JobDataMap();
                    jobDataMap.put("moduleOrganization", module.getOrganization().getName());
                    jobDataMap.put("moduleName", module.getName());
                    jobDataMap.put("moduleProvider", module.getProvider());

                    JobDetail jobDetail = JobBuilder.newJob().ofType(DeleteStorageCacheJob.class)
                            .storeDurably()
                            .setJobData(jobDataMap)
                            .withIdentity(DeleteStorageCacheJob.JOB_PREFIX + UUID.randomUUID())
                            .withDescription("ModuleDeleteStorage")
                            .build();

                    Trigger trigger = TriggerBuilder.newTrigger()
                            .startNow()
                            .forJob(jobDetail)
                            .withIdentity(DeleteStorageCacheJob.JOB_PREFIX + UUID.randomUUID())
                            .withDescription("ModuleDeleteStorageV1")
                            .startNow()
                            .build();

                    log.info("Create Schedule to delete module cache form storage: {}", jobDetail.getKey());
                    scheduler.scheduleJob(jobDetail, trigger);
                } catch (SchedulerException e) {
                    log.error(e.getMessage());
                }
                break;
            default:
                log.warn("Hook not supported in module");
                break;
        }
    }

    private boolean usesWebhook(Module module) {
        return moduleRefreshProperties.getWebhook().isEnabled() && ModuleRefreshTransactions.canRegisterWebhook(module);
    }

    private void scheduleWebhookSync(String source) {
        String normalizedUrl = RepoUrlNormalizer.normalize(source);
        if (normalizedUrl != null && !normalizedUrl.isBlank()) {
            try {
                repoWebhookSyncScheduler.scheduleSync(normalizedUrl, null);
            } catch (RuntimeException e) {
                // POSTCOMMIT: the module change is saved, so a failed sync request must not fail the request.
                log.error("Could not schedule the repository webhook sync for {}", normalizedUrl, e);
            }
        }
    }

    private void validateRegistrySystem(Module module) {
        if (module.getProvider() == null || !module.getProvider().matches(VALID_REGISTRY_SYSTEM_PATTERN)) {
            throw new ModuleManagementException(HttpStatus.BAD_REQUEST.value(),
                    module.getProvider() + " is not a valid provider. Provider is the OpenTofu/Terraform module "
                            + "registry system (the last path segment of the module address, e.g. aws), not the "
                            + "repository name, and must match " + VALID_REGISTRY_SYSTEM_PATTERN + ".");
        }
    }

    private void validateFolder(Module module) {
        // The folder is resolved inside the cloned repository and must not leave it.
        String folder = module.getFolder();
        if (folder != null && (folder.contains("\\") || folder.contains("\0")
                || Arrays.asList(folder.split("/")).contains(".."))) {
            throw new ModuleManagementException(HttpStatus.BAD_REQUEST.value(),
                    "The module folder must be a path inside the repository, without '..' segments or backslashes.");
        }
    }

    private void validateModuleRelationships(Module module) {
        UUID orgId = module.getOrganization() != null ? module.getOrganization().getId() : null;
        if (module.getVcs() != null) {
            UUID vcsOrgId = module.getVcs().getOrganization() != null
                    ? module.getVcs().getOrganization().getId()
                    : null;
            if (orgId == null || vcsOrgId == null || !orgId.equals(vcsOrgId)) {
                throw new ModuleManagementException(HttpStatus.FORBIDDEN.value(),
                        "VCS does not belong to the module organization");
            }
        }
        if (module.getSsh() != null) {
            UUID sshOrgId = module.getSsh().getOrganization() != null
                    ? module.getSsh().getOrganization().getId()
                    : null;
            if (orgId == null || sshOrgId == null || !orgId.equals(sshOrgId)) {
                throw new ModuleManagementException(HttpStatus.FORBIDDEN.value(),
                        "SSH does not belong to the module organization");
            }
        }
    }

    private void validateSource(Module module) {
        // The connection's token is sent to the module source, so the source must be on the connection's own host.
        if (module.getVcs() != null && !VcsApiUrlValidator.isAllowedGitSource(module.getVcs(), module.getSource())) {
            throw new ModuleManagementException(HttpStatus.BAD_REQUEST.value(),
                    "The module source must be a repository URL on the VCS connection's host ("
                            + String.join(", ", VcsApiUrlValidator.allowedGitHosts(module.getVcs())) + ").");
        }
    }

    private void validateNoDuplicateModule(Module module) {
        List<Module> matches = moduleRepository.findAllByOrganizationIdAndNameAndProvider(
                module.getOrganization().getId(), module.getName(), module.getProvider());
        boolean conflict = matches.stream().anyMatch(match -> !match.getId().equals(module.getId()));
        if (conflict) {
            throw new ModuleManagementException(HttpStatus.CONFLICT.value(),
                    "Module " + module.getName() + " with provider " + module.getProvider()
                            + " already exists in this organization.");
        }
    }

    private void checkAndCreateGitHubAppToken(Module module) {
        if (module.getVcs() == null || module.getVcs().getConnectionType() == VcsConnectionType.OAUTH
                || module.getVcs().getVcsType() != VcsType.GITHUB)
            return;
        String[] ownerAndRepo;
        try {
            ownerAndRepo = Arrays
                    .copyOfRange(new URI(module.getSource()).getPath().replaceAll("\\.git$", "").split("/"), 1, 3);
            gitHubTokenService.getGitHubAppToken(module.getVcs(), ownerAndRepo);
            log.debug("Successfully fetched GitHub App Token for module {}/{}/{}", module.getOrganization().getName(),
                    module.getName(), module.getProvider());
        } catch (URISyntaxException | JsonProcessingException | NoSuchAlgorithmException | InvalidKeySpecException
                | VcsTokenAcquisitionException e) {
            log.error("Failed to fetch GitHub App Token for module {}/{}/{}, error {}",
                    module.getOrganization().getName(), module.getName(), module.getProvider(), e.getMessage());
        }
    }
}
