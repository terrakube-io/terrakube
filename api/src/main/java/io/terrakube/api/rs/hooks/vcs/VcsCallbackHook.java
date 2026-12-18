package io.terrakube.api.rs.hooks.vcs;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import lombok.AllArgsConstructor;

/**
 * The OAuth callback path names a connection by its callback id, or by its id when it has none. A callback id that
 * another connection already uses as its callback id or its id would make the path ambiguous, so it is refused.
 * Bound to CREATE of the entity and to UPDATE of the callback field only, so rows that shared a callback id before
 * this check stay editable and linkable to workspaces. The callback itself resolves an ambiguous path by the OAuth state (VcsOAuthStateService), which also covers rows
 * written before this check and two concurrent writes that both pass it: this check is best effort, and the database
 * has no unique index on the column. A 409 tells a VCS manager that a callback id is in use somewhere; callback ids
 * are random UUIDs registered at the provider, so that is accepted.
 */
@AllArgsConstructor
public class VcsCallbackHook implements LifeCycleHook<Vcs> {

    VcsRepository vcsRepository;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation, LifeCycleHookBinding.TransactionPhase phase,
            Vcs vcs, RequestScope requestScope, Optional<ChangeSpec> changes) {
        String callback = vcs.getCallback();
        if (callback == null || callback.isBlank()) {
            return;
        }
        boolean usedElsewhere = vcsRepository.findAllByCallback(callback).stream()
                .anyMatch(other -> !other.getId().equals(vcs.getId()));
        UUID asId = parseUuid(callback);
        if (asId != null && !asId.equals(vcs.getId()) && vcsRepository.existsById(asId)) {
            usedElsewhere = true;
        }
        if (usedElsewhere) {
            throw new VcsCallbackException(HttpStatus.CONFLICT.value(),
                    "This callback id is already in use. Use a new random value, or leave it empty.");
        }
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
