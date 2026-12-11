package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.provider.publish.ProviderPublishEventRecorder;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentation;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import lombok.AllArgsConstructor;

import java.util.Optional;

/** Records who deleted a documentation set (its pages go with it by cascade). */
@AllArgsConstructor
public class ProviderDocumentationManageHook implements LifeCycleHook<ProviderDocumentation> {

    private final ProviderPublishEventRecorder eventRecorder;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
                        ProviderDocumentation documentation, RequestScope requestScope, Optional<ChangeSpec> changes) {
        Version version = documentation.getVersion();
        if (operation != LifeCycleHookBinding.Operation.DELETE || version == null || version.getProvider() == null) {
            return;
        }
        eventRecorder.recordEvent(version.getProvider().getOrganization(), ProviderPublishAction.documentation_deleted,
                version.getProvider().getName(), version.getVersionNumber(), documentation.getPageCount() + " pages");
    }
}
