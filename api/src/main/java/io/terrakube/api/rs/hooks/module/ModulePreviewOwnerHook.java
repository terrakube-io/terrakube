package io.terrakube.api.rs.hooks.module;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.module.Module;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.UUID;

/** Preview archives belong to the publishing organization, even while their versions are removed. */
@RequiredArgsConstructor
public class ModulePreviewOwnerHook implements LifeCycleHook<Module> {
    private final ModuleRepository modules;
    private final ModuleVersionRepository versions;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Module module, RequestScope scope,
                        Optional<ChangeSpec> changes) {
        if (module.getId() == null) {
            return;
        }
        UUID target = module.getOrganization() == null ? null : module.getOrganization().getId();
        if (modules.lockPreviewOwner(module.getId()).filter(owner -> !owner.equals(target)).isPresent()
                && versions.hasSnapshots(module.getId())) {
            throw new ModuleManagementException(HttpStatus.CONFLICT.value(),
                    "A module with published previews cannot be moved to another organization.");
        }
    }
}
