package io.terrakube.api.rs.hooks.module;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.ModuleShareRepository;
import io.terrakube.api.rs.module.Module;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

import java.util.Objects;
import java.util.Optional;

/** A grant for one repository or monorepo folder must not carry over to another. */
@RequiredArgsConstructor
public class ModuleShareSourceHook implements LifeCycleHook<Module> {
    private final ModuleShareRepository shares;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Module module, RequestScope scope,
                        Optional<ChangeSpec> changes) {
        if (changes.isPresent() && Objects.equals(changes.get().getOriginal(), changes.get().getModified())) {
            return;
        }
        if (module.getId() != null && shares.lockOrigin(module.getId()).isPresent()
                && shares.existsByModuleId(module.getId())) {
            throw new ModuleManagementException(HttpStatus.CONFLICT.value(),
                    "Revoke the module shares before changing its organization, source, folder or tag prefix.");
        }
    }
}
