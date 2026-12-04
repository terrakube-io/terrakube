package io.terrakube.api.plugin.scheduler.reconciliation;

import com.yahoo.elide.core.security.User;
import io.terrakube.api.plugin.security.groups.GroupService;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;

/**
 * Gate for the scheduler reconciliation admin endpoint. Only users whose groups include the configured
 * instance owner are granted admin access. Every internal token is denied: an executor service token is
 * the identity of one job (ExecutorServiceScope), and this endpoint acts on the jobs of every organization.
 */
@Service
public class SchedulerReconciliationAccessService {

    private final String instanceOwner;
    private final GroupService groupService;

    public SchedulerReconciliationAccessService(@Value("${io.terrakube.owner}") String instanceOwner,
            GroupService groupService) {
        this.instanceOwner = instanceOwner;
        this.groupService = groupService;
    }

    public boolean isAdmin(Authentication authentication) {
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            return false;
        }
        // An internal token is the identity of one job or one component, never of an administrator
        if (InternalTokenClassifier.classify(token.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return false;
        }
        // Effective groups: a federated token acts as its Federated credentials, not as its groups claim
        return groupService.getEffectiveGroups(new User(token)).contains(instanceOwner);
    }
}
