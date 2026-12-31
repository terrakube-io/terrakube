package io.terrakube.api.rs.hooks.registry;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.security.request.RequestScopedMemo;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleShare;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Invalidate the old address as well as the new one when a resource is renamed or moved. */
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
        if (resource instanceof Provider provider) {
            providerChanged(provider, phase, change);
            return;
        }
        if (phase != TransactionPhase.POSTCOMMIT) {
            return;
        }
        switch (resource) {
            case ModuleShare share -> {
                if (share.getModule() != null) {
                    moduleChanged(share.getModule(), phase, Optional.empty());
                }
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

    // Elide calls the hook once per changed field. Keep the first value of each part of the
    // address before flushing, including the name of the original owning organisation.
    private static void remember(String namespace, UUID id, ChangeSpec change) {
        RequestScopedMemo.memoize(namespace, List.of(id, change.getFieldName()), () -> {
            Object original = change.getOriginal();
            return original instanceof Organization owner ? owner.getName() : (String) original;
        });
    }

    private static String previous(String namespace, UUID id, String field, String current) {
        return RequestScopedMemo.memoize(namespace, List.of(id, field), () -> current);
    }

    private void moduleChanged(Module module, TransactionPhase phase, Optional<ChangeSpec> change) {
        if (module.getId() == null || module.getOrganization() == null) {
            return;
        }
        String namespace = RegistryChangeHook.class.getName() + ".module";
        if (phase == TransactionPhase.PREFLUSH) {
            change.ifPresent(field -> remember(namespace, module.getId(), field));
        } else if (phase == TransactionPhase.POSTCOMMIT) {
            RequestScopedMemo.memoize(namespace, List.of(module.getId()), () -> {
                String org = module.getOrganization().getName();
                String previousOrg = previous(namespace, module.getId(), "organization", org);
                String previousName = previous(namespace, module.getId(), "name", module.getName());
                String previousProvider = previous(namespace, module.getId(), "provider", module.getProvider());
                if (!Objects.equals(previousOrg, org) || !Objects.equals(previousName, module.getName())
                        || !Objects.equals(previousProvider, module.getProvider())) {
                    feed.module(previousOrg, previousName, previousProvider);
                }
                feed.module(org, module.getName(), module.getProvider());
                return true;
            });
        }
    }

    private void providerChanged(Provider provider, TransactionPhase phase, Optional<ChangeSpec> change) {
        if (provider.getId() == null || provider.getOrganization() == null) {
            return;
        }
        String namespace = RegistryChangeHook.class.getName() + ".provider";
        if (phase == TransactionPhase.PREFLUSH) {
            change.ifPresent(field -> remember(namespace, provider.getId(), field));
        } else if (phase == TransactionPhase.POSTCOMMIT) {
            String org = provider.getOrganization().getName();
            String previousOrg = previous(namespace, provider.getId(), "organization", org);
            String previousName = previous(namespace, provider.getId(), "name", provider.getName());
            if (!Objects.equals(previousOrg, org) || !Objects.equals(previousName, provider.getName())) {
                providerChanged(previousOrg, previousName);
            }
            providerChanged(org, provider.getName());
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
