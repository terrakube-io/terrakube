package io.terrakube.api.rs.checks.module;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.User;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleShare;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/** Protect both the grant and the parent relationship, including its list of resource identifiers. */
@Component
@SecurityCheck(TeamManageModuleShare.RULE)
public class TeamManageModuleShare extends OperationCheck<Object> {

    public static final String RULE = "team manage module share";

    @Value("${io.terrakube.token.issuer-uri:}")
    String issuerUri;

    @Autowired
    AuthenticatedUser authenticatedUser;

    @Autowired
    MembershipService membershipService;

    @Autowired
    RbacService rbacService;

    boolean interactive(User user) {
        return user != null && user.getPrincipal() instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated()
                && InternalTokenClassifier.classify(jwt.getTokenAttributes()) == InternalTokenType.NOT_INTERNAL
                && issuerUri != null && !issuerUri.isBlank()
                && issuerUri.equals(String.valueOf(jwt.getTokenAttributes().get("iss")))
                && jwt.getToken().getSubject() != null && !jwt.getToken().getSubject().isBlank()
                && jwt.getToken().getExpiresAt() != null && jwt.getToken().getExpiresAt().isAfter(Instant.now())
                && !authenticatedUser.isServiceAccount(user);
    }

    @Override
    public boolean ok(Object entity, RequestScope scope, Optional<ChangeSpec> changes) {
        User user = scope == null ? null : scope.getUser();
        if (!interactive(user)) {
            return false;
        }
        // Publishing may be automated. Extending the audience to a different organization is a
        // separate, interactive decision by a module manager of the owning organization.
        Object parent = entity instanceof ModuleShare grant ? grant.getModule() : entity;
        return parent instanceof Module module && module.getOrganization() != null
                && !module.getOrganization().isDisabled() && module.getOrganization().getId() != null
                && membershipService.checkTeamPermission(user, module.getOrganization().getTeam(),
                        rbacService::canManageModule);
    }
}
