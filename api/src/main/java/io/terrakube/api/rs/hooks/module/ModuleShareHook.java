package io.terrakube.api.rs.hooks.module;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.ModuleShareRepository;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleShare;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@RequiredArgsConstructor
public class ModuleShareHook implements LifeCycleHook<ModuleShare> {

    private final ModuleShareRepository shares;

    @Override
    public void execute(Operation operation, TransactionPhase phase, ModuleShare grant, RequestScope scope,
                        Optional<ChangeSpec> changes) {
        Module module = grant.getModule();
        UUID consumer = parseConsumer(grant.getConsumerId());
        if (module == null || module.getId() == null || module.getOrganization() == null
                || module.getOrganization().isDisabled() || consumer == null
                || consumer.equals(module.getOrganization().getId()) || shares.enabledConsumer(consumer).isEmpty()) {
            throw new ModuleManagementException(HttpStatus.BAD_REQUEST.value(),
                    "Choose another enabled organization by ID.");
        }

        grant.setConsumerId(consumer.toString());
        var origin = shares.lockOrigin(module.getId()).orElseThrow(ModuleShareHook::originChanged);
        if (!Objects.equals(origin.getOwnerId(), module.getOrganization().getId())
                || !Objects.equals(origin.getSource(), module.getSource())
                || !Objects.equals(origin.getFolder(), module.getFolder())
                || !Objects.equals(origin.getTagPrefix(), module.getTagPrefix())) {
            throw originChanged();
        }
        if (shares.existsByModuleIdAndConsumerId(module.getId(), grant.getConsumerId())) {
            throw new ModuleManagementException(HttpStatus.CONFLICT.value(),
                    "This module is already shared with that organization.");
        }
    }

    private static UUID parseConsumer(String value) {
        if (value == null || value.length() != 36) {
            return null;
        }
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static ModuleManagementException originChanged() {
        return new ModuleManagementException(HttpStatus.CONFLICT.value(),
                "The module changed. Reload it before sharing.");
    }
}
