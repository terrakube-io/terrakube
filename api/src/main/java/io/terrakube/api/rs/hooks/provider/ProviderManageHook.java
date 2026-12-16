package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.provider.publish.ProviderNames;
import io.terrakube.api.plugin.provider.publish.ProviderPublishEventRecorder;
import io.terrakube.api.plugin.provider.publish.ProviderPublishService;
import io.terrakube.api.plugin.scheduler.provider.ProviderRefreshService;
import io.terrakube.api.plugin.scheduler.provider.ProviderStorageCleanup;
import io.terrakube.api.repository.ProviderRepository;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import org.springframework.http.HttpStatus;
import io.terrakube.api.rs.provider.Provider;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;

import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Elide lifecycle hook for the Provider entity.
 * On CREATE: schedules a ProviderRefreshJob to immediately fetch versions from the public registry.
 * On UPDATE: ensures a refresh job exists, creates one if missing.
 */
@AllArgsConstructor
@Slf4j
public class ProviderManageHook implements LifeCycleHook<Provider> {

    Scheduler scheduler;
    ProviderRefreshService providerRefreshService;
    ProviderRepository providerRepository;
    ProviderPublishEventRecorder eventRecorder;
    ProviderStorageCleanup storageCleanup;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
                        LifeCycleHookBinding.TransactionPhase transactionPhase,
                        Provider provider, RequestScope requestScope,
                        Optional<ChangeSpec> optional) {

        log.info("ProviderManageHook {} phase {} for provider {}",
                operation, transactionPhase, provider.getName());

        switch (operation) {
            case CREATE:
                onCreate(transactionPhase, provider);
                break;
            case UPDATE:
                refuseDuplicateName(provider);
                checkNextProviderRefresh(provider);
                break;
            case DELETE:
                onDelete(transactionPhase, provider);
                break;
            default:
                break;
        }
    }

    private void onCreate(LifeCycleHookBinding.TransactionPhase transactionPhase, Provider provider) {
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
            validateNewProvider(provider);
            return;
        }
        if (transactionPhase != LifeCycleHookBinding.TransactionPhase.POSTCOMMIT) {
            return;
        }
        if (provider.isHosted()) {
            eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.provider_created,
                    provider.getName(), null, null);
        }
        // Only schedule refresh for imported providers (from public registry)
        if (provider.isImported() && provider.getRegistryNamespace() != null) {
            try {
                log.info("Scheduling provider refresh for {}/{}", provider.getRegistryNamespace(), provider.getName());
                providerRefreshService.createTask(300, provider.getId().toString(), true);
            } catch (SchedulerException e) {
                log.error("Failed to create provider refresh task for {}: {}",
                        provider.getName(), e.getMessage());
            }
        }
    }

    private void onDelete(LifeCycleHookBinding.TransactionPhase transactionPhase, Provider provider) {
        // After the commit: the versions, platforms and documentation are gone by cascade; now the files.
        if (transactionPhase == LifeCycleHookBinding.TransactionPhase.POSTCOMMIT && provider.isHosted()) {
            storageCleanup.schedule(ProviderPublishService.providerPrefix(provider));
            eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.provider_deleted,
                    provider.getName(), null, null);
        }
    }

    /**
     * A provider's name is its address in the registry, so it must be unique in the organization, without regard to
     * letter case. A hosted provider's name is also part of every release file name and must follow
     * {@link ProviderNames#isValidHostedName}; a hosted provider is never imported.
     */
    private void validateNewProvider(Provider provider) {
        if (provider.getOrganization() == null) {
            throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(), "Create providers under an organization.");
        }
        if (provider.isHosted()) {
            if (provider.isImported() || provider.getRegistryNamespace() != null) {
                throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                        "A custom provider is not imported from a public registry: leave imported and registryNamespace unset.");
            }
            if (!ProviderNames.isValidHostedName(provider.getName())) {
                throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                        "\"" + provider.getName() + "\" is not a valid provider name. " + ProviderNames.hostedNameRule());
            }
        }
        refuseDuplicateName(provider);
    }

    private void refuseDuplicateName(Provider provider) {
        if (provider.getOrganization() != null && provider.getName() != null && providerRepository.existsByOrganizationIdAndNameIgnoreCaseAndIdNot(
                provider.getOrganization().getId(), provider.getName(),
                provider.getId() == null ? UUID.randomUUID() : provider.getId())) {
            throw new ProviderManagementException(HttpStatus.CONFLICT.value(),
                    "The organization already has a provider named " + provider.getName() + ".");
        }
    }

    /**
     * On update, check if a refresh trigger exists. If not, create one.
     */
    private void checkNextProviderRefresh(Provider provider) {
        if (provider.isHosted() || !provider.isImported() || provider.getRegistryNamespace() == null) return;

        try {
            String triggerKey = providerRefreshService.getJobPrefix() + provider.getId();
            Trigger trigger = scheduler.getTrigger(TriggerBuilder.newTrigger()
                    .withIdentity(triggerKey)
                    .build().getKey());

            if (trigger != null) {
                Date nextFireTime = trigger.getNextFireTime();
                log.info("Next provider refresh for {}/{}: {}", provider.getRegistryNamespace(), provider.getName(), nextFireTime);
            } else {
                log.info("No refresh trigger found for {}/{}, creating one", provider.getRegistryNamespace(), provider.getName());
                providerRefreshService.createTask(300, provider.getId().toString(), true);
            }
        } catch (SchedulerException e) {
            log.error("Failed to check/create provider refresh trigger: {}", e.getMessage());
        }
    }
}
