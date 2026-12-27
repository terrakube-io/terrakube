package io.terrakube.api.rs.hooks.vcs;

import java.util.Objects;
import java.util.Optional;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;

/**
 * An OAuth connection was authorized with its client id, client secret and endpoint. When one of them changes, the
 * connection goes back to PENDING so it can be connected again. The stored tokens are kept until then.
 */
public class VcsOAuthSettingsHook implements LifeCycleHook<Vcs> {

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
            Vcs vcs, RequestScope requestScope, Optional<ChangeSpec> changes) {
        boolean changed = changes
                .map(change -> !Objects.equals(normalize(change.getOriginal()), normalize(change.getModified())))
                .orElse(false);
        if (changed && VcsOAuthStateService.usesOAuth(vcs)) {
            vcs.setStatus(VcsStatus.PENDING);
        }
    }

    // An unset value and an empty one are the same setting.
    private static Object normalize(Object value) {
        return "".equals(value) ? null : value;
    }
}
