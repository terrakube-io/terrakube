package io.terrakube.api.rs.hooks.workspace;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.workspace.favorite.WorkspaceFavorite;
import lombok.AllArgsConstructor;

import java.util.Optional;

/**
 * A favorite belongs to whoever creates it: userId is the caller's email, whatever the request sent. It runs before
 * Elide checks the new favorite, so the read that answers the request sees the caller as its owner.
 */
@AllArgsConstructor
public class WorkspaceFavoriteOwnerHook implements LifeCycleHook<WorkspaceFavorite> {

    AuthenticatedUser authenticatedUser;

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase, WorkspaceFavorite favorite,
            RequestScope requestScope, Optional<ChangeSpec> changeSpec) {
        String email = authenticatedUser.getEmail(requestScope.getUser());
        if (email == null || email.isBlank()) {
            throw new BadRequestException("Only a user with an email can star a workspace");
        }
        favorite.setUserId(email);
    }
}
