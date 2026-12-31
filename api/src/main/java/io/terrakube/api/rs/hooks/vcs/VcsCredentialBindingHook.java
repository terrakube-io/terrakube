package io.terrakube.api.rs.hooks.vcs;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.metamodel.Attribute;
import lombok.RequiredArgsConstructor;

/** Credentials issued to one provider must not follow edits to its destinations. */
@RequiredArgsConstructor
public class VcsCredentialBindingHook implements LifeCycleHook<Vcs> {
    private final EntityManager entityManager;

    @Override
    public void execute(Operation operation, TransactionPhase phase, Vcs vcs, RequestScope scope,
            Optional<ChangeSpec> changes) {
        Set<String> fields = vcs.getCredentialChanges();
        if (phase == TransactionPhase.PREFLUSH) {
            changes.filter(change -> !Objects.equals(change.getOriginal(), change.getModified()))
                    .ifPresent(change -> {
                        String field = change.getFieldName();
                        fields.add(field);
                        // Elide can build the GraphQL selection before running PRECOMMIT.
                        if ("endpoint".equals(field) || "apiUrl".equals(field) || "clientId".equals(field)) {
                            vcs.setStatus(VcsStatus.PENDING);
                            vcs.setAccessToken(null);
                            vcs.setRefreshToken(null);
                            vcs.setTokenExpiration(null);
                        }
                    });
            return;
        }
        if (fields.isEmpty()) {
            return;
        }
        if (fields.contains("vcsType") || fields.contains("connectionType")) {
            throw new BadRequestException("Create a new VCS connection to change the provider or authentication mode.");
        }
        boolean endpointChanged = fields.contains("endpoint");
        if (!endpointChanged && !fields.contains("apiUrl") && !fields.contains("clientId")) {
            return;
        }
        // Older GitHub App connections can have a key even with a null or OAuth connection type.
        if (vcs.getConnectionType() == VcsConnectionType.STANDALONE || vcs.getVcsType() == VcsType.AZURE_SP_MI
                || (vcs.getPrivateKey() != null && !vcs.getPrivateKey().isBlank())) {
            throw new BadRequestException("Create a new VCS connection to change this provider URL or application ID.");
        }
        if (endpointChanged && fields.contains("clientSecret")) {
            throw new BadRequestException("Save the VCS endpoint first, then set the new client secret and reconnect.");
        }
        disconnect(vcs, endpointChanged);
        fields.clear();
    }

    private void disconnect(Vcs vcs, boolean clearSecret) {
        // A callback or refresh can commit after Elide reads the connection. Clear the database columns
        // even when the original in-memory values were null, then synchronize the managed entity.
        String update = "update vcs v set v.accessToken = null, v.refreshToken = null, "
                + "v.tokenExpiration = null, v.status = PENDING"
                + (clearSecret ? ", v.clientSecret = null" : "")
                + resetOAuthState()
                + " where v.id = :id and (v.privateKey is null or trim(v.privateKey) = '')";
        if (entityManager.createQuery(update).setParameter("id", vcs.getId()).executeUpdate() != 1) {
            throw new BadRequestException("The VCS connection changed. Reload it before editing.");
        }
        entityManager.refresh(vcs);
    }

    // The older supported model has neither OAuth state nor refresh leases. Use only mapped columns.
    private String resetOAuthState() {
        Set<String> attributes = entityManager.getMetamodel().entity(Vcs.class).getAttributes().stream()
                .map(Attribute::getName).collect(Collectors.toSet());
        String reset = "";
        if (attributes.contains("refreshClaim")) {
            reset += ", v.refreshClaim = null, v.refreshAfter = null, v.refreshFailures = null";
        }
        if (attributes.contains("oauthStateHash")) {
            reset += ", v.oauthStateHash = null, v.oauthStateExpiration = null";
        }
        return reset;
    }
}
