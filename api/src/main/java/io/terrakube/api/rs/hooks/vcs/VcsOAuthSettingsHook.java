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

public class VcsOAuthSettingsHook implements LifeCycleHook<Vcs> {

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
            Vcs vcs, RequestScope requestScope, Optional<ChangeSpec> changes) {
        boolean changed = changes
                .map(change -> !Objects.equals(normalize(change.getOriginal()), normalize(change.getModified())))
                .orElse(false);
        if (!changed || !VcsOAuthStateService.usesOAuth(vcs)) {
            return;
        }
        vcs.setStatus(VcsStatus.PENDING);
        vcs.setAccessToken(null);
        vcs.setRefreshToken(null);
        vcs.setTokenExpiration(null);
    }

    private static String normalize(Object value) {
        return Objects.toString(value, "");
    }
}
