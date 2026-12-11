package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.provider.publish.ProviderPublishEventRecorder;
import io.terrakube.api.plugin.provider.publish.ProviderPublishService;
import io.terrakube.api.plugin.scheduler.provider.ProviderStorageCleanup;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * After a hosted provider version is deleted (its platforms and documentation go with it by cascade), records who did
 * it and schedules the deletion of its stored files.
 */
@AllArgsConstructor
public class ProviderVersionManageHook implements LifeCycleHook<Version> {

    private static final Pattern PROTOCOLS = Pattern.compile("(?=.{1,64}$)\\d+\\.\\d+(?:,\\d+\\.\\d+)*+");

    private final ProviderStorageCleanup storageCleanup;
    private final ProviderPublishEventRecorder eventRecorder;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
                        Version version, RequestScope requestScope, Optional<ChangeSpec> changes) {
        Provider provider = version.getProvider();
        if (provider == null || !provider.isHosted()) {
            return;
        }
        if (operation == LifeCycleHookBinding.Operation.UPDATE) {
            // The registry splits this value and serves it to the CLIs: keep it in the manifest's form.
            if (version.getProtocols() == null || !PROTOCOLS.matcher(version.getProtocols()).matches()) {
                throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Protocol versions are written like 5.0 or 5.0,6.0 (at most 64 characters).");
            }
            return;
        }
        if (operation != LifeCycleHookBinding.Operation.DELETE) {
            return;
        }
        storageCleanup.schedule(ProviderPublishService.versionPrefix(provider, version));
        eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.version_deleted, provider.getName(),
                version.getVersionNumber(), null);
    }
}
