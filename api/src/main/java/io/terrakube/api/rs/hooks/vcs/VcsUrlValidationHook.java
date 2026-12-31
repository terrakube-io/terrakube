package io.terrakube.api.rs.hooks.vcs;

import java.util.Optional;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.vcs.VcsUrlPolicy;
import io.terrakube.api.rs.vcs.Vcs;
import lombok.RequiredArgsConstructor;

/** Keep provider defaults and callback destinations consistent for JSON:API and GraphQL writes. */
@RequiredArgsConstructor
public class VcsUrlValidationHook implements LifeCycleHook<Vcs> {
    private final VcsUrlPolicy policy;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Vcs vcs, RequestScope scope,
            Optional<ChangeSpec> changes) {
        policy.validationError(vcs).ifPresent(error -> {
            throw new BadRequestException(error);
        });
        if (vcs.getEndpoint() != null && vcs.getEndpoint().isBlank()) {
            vcs.setEndpoint(null);
        }
        if (vcs.getApiUrl() != null && vcs.getApiUrl().isBlank()) {
            vcs.setApiUrl(null);
        }
    }
}
