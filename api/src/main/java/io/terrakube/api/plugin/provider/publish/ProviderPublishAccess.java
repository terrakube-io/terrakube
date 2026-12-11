package io.terrakube.api.plugin.provider.publish;

import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.checks.membership.MembershipService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Who may publish: a person, personal access token, team token or federated token with "manage providers" on a team
 * of the organization in the path. Every internal token is refused: a runner, the executor and the registry have no
 * business publishing. An organization that does not exist is refused the same way as one the caller may not publish
 * to, so the endpoint does not reveal which organizations exist.
 */
@Service
@RequiredArgsConstructor
public class ProviderPublishAccess {

    private final OrganizationRepository organizationRepository;
    private final MembershipService membershipService;
    private final RbacService rbacService;

    @Transactional(readOnly = true)
    public Organization authorize(Authentication authentication, String organizationName) {
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            throw forbidden(organizationName);
        }
        if (InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            throw new ProviderPublishException(HttpStatus.FORBIDDEN, "forbidden",
                    "Internal tokens cannot publish providers.", null);
        }
        Organization organization = organizationRepository.getOrganizationByName(organizationName);
        if (organization == null || !membershipService.checkTeamPermission(new User(jwt), organization.getTeam(),
                rbacService::canManageProvider)) {
            throw forbidden(organizationName);
        }
        return organization;
    }

    private static ProviderPublishException forbidden(String organizationName) {
        return new ProviderPublishException(HttpStatus.FORBIDDEN, "forbidden",
                "You may not publish providers in organization " + organizationName
                        + ". Publishing needs \"Manage providers\" on one of its teams.", null);
    }
}
