package io.terrakube.api.rs.hooks.provider;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Version;
import org.springframework.http.HttpStatus;

import java.util.Optional;

/**
 * Refuses moving a provider version, platform, or documentation row from one parent to another. The rows of a
 * provider are named after it (release file names embed the provider name and version), so a move would detach
 * them from their files. Clearing the parent stays allowed because Elide does that while it deletes a row.
 */
public class ProviderParentGuardHook implements LifeCycleHook<Object> {

    private static boolean isHosted(Object parent) {
        if (parent instanceof Provider provider) {
            return provider.isHosted();
        }
        if (parent instanceof Version version) {
            return version.getProvider() != null && version.getProvider().isHosted();
        }
        return false;
    }

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
                        Object entity, RequestScope requestScope, Optional<ChangeSpec> changes) {
        changes.ifPresent(change -> {
            Object original = change.getOriginal();
            Object modified = change.getModified();
            if (original != null && modified != null && !original.equals(modified)) {
                throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                        "A provider version, platform, or documentation set cannot be moved to another parent.");
            }
            if (original == null && modified != null && isHosted(modified)) {
                throw new ProviderManagementException(HttpStatus.BAD_REQUEST.value(),
                        "Rows of a custom provider are created by publishing its files, not attached through the API.");
            }
        });
    }
}
