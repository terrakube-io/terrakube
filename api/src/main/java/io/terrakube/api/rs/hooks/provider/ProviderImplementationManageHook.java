package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.provider.publish.ProviderPublishEventRecorder;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import lombok.AllArgsConstructor;

import java.util.Optional;

/**
 * Records the deletion of a hosted platform. Its stored package stays until the version is deleted (research D12):
 * files are only ever deleted by version or provider prefix, so a delete cannot race a re-upload of the same platform.
 */
@AllArgsConstructor
public class ProviderImplementationManageHook implements LifeCycleHook<Implementation> {

    private final ProviderPublishEventRecorder eventRecorder;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
                        Implementation platform, RequestScope requestScope, Optional<ChangeSpec> changes) {
        Provider provider = platform.getVersion() == null ? null : platform.getVersion().getProvider();
        if (operation != LifeCycleHookBinding.Operation.DELETE || provider == null || !provider.isHosted()) {
            return;
        }
        eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.platform_deleted, provider.getName(),
                platform.getVersion().getVersionNumber(), platform.getOs() + "_" + platform.getArch());
    }
}
