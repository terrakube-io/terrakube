package io.terrakube.api.rs.hooks.vcs;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import lombok.RequiredArgsConstructor;

import java.util.Objects;
import java.util.Optional;

@RequiredArgsConstructor
public class VcsOAuthSettingsHook implements LifeCycleHook<Vcs> {
    private final VcsRepository repository;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Vcs vcs, RequestScope scope,
            Optional<ChangeSpec> changes) {
        // A Connect may have started after Elide loaded a row with both state fields null.
        // Clear them in the database in the edit transaction, even in that case.
        changes.filter(change -> !Objects.equals(change.getOriginal(), change.getModified()))
                .ifPresent(change -> repository.invalidateOAuthState(vcs.getId()));
    }
}
