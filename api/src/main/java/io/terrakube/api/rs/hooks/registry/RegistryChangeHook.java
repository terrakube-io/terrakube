package io.terrakube.api.rs.hooks.registry;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.security.request.RequestScopedMemo;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Invalidate the old address as well as the new one when the publisher renames a resource. */
@RequiredArgsConstructor
public class RegistryChangeHook implements LifeCycleHook<Object> {
    private final RegistryChangeFeed feed;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Object resource, RequestScope scope,
                        Optional<ChangeSpec> change) {
        if (resource instanceof Module module) {
            moduleChanged(module, phase, change);
            return;
        }
        if (phase != TransactionPhase.POSTCOMMIT) {
            return;
        }
        switch (resource) {
            case Provider provider -> {
                if (provider.getOrganization() != null) {
                    change.ifPresent(field -> {
                        if (field.getOriginal() instanceof String original && !original.equals(field.getModified())) {
                            providerChanged(provider.getOrganization().getName(), original);
                        }
                    });
                }
                providerChanged(provider);
            }
            case Version version -> providerChanged(version.getProvider());
            case Implementation platform -> {
                if (platform.getVersion() != null) {
                    providerChanged(platform.getVersion().getProvider());
                }
            }
            default -> { }
        }
    }

    private void moduleChanged(Module module, TransactionPhase phase, Optional<ChangeSpec> change) {
        if (module.getId() == null || module.getOrganization() == null) {
            return;
        }
        // Both fields can change in one PATCH. Collect the two originals before any POSTCOMMIT
        // hook so we never evict a combination of old and new values that was not published.
        String namespace = RegistryChangeHook.class.getName() + ".module";
        if (phase == TransactionPhase.PREFLUSH) {
            change.ifPresent(field -> RequestScopedMemo.memoize(namespace, List.of(module.getId(), field.getFieldName()),
                    field::getOriginal));
        } else if (phase == TransactionPhase.POSTCOMMIT) {
            RequestScopedMemo.memoize(namespace, List.of(module.getId()), () -> {
                String org = module.getOrganization().getName();
                String previousName = RequestScopedMemo.memoize(namespace, List.of(module.getId(), "name"), module::getName);
                String previousProvider = RequestScopedMemo.memoize(namespace, List.of(module.getId(), "provider"), module::getProvider);
                if (!Objects.equals(previousName, module.getName())
                        || !Objects.equals(previousProvider, module.getProvider())) {
                    feed.module(org, previousName, previousProvider);
                }
                feed.module(org, module.getName(), module.getProvider());
                return true;
            });
        }
    }

    private void providerChanged(Provider provider) {
        if (provider != null && provider.getOrganization() != null) {
            providerChanged(provider.getOrganization().getName(), provider.getName());
        }
    }

    private void providerChanged(String organization, String name) {
        if (organization == null || name == null) {
            return;
        }
        // Deleting a platform also changes its version's inverse relationship. Both hooks run
        // after the same commit, so send one hint per provider address for the request.
        RequestScopedMemo.memoize(RegistryChangeHook.class.getName(), List.of(organization, name), () -> {
            feed.provider(organization, name);
            return true;
        });
    }
}
