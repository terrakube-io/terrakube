package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.checks.membership.MembershipService;
import io.terrakube.api.rs.provider.documentation.ProviderDocumentationPage;

import java.util.Optional;

/** A page is readable when its documentation set is (see {@link TeamViewProviderDocumentation}). */
@SecurityCheck(TeamViewProviderDocumentationPage.RULE)
public class TeamViewProviderDocumentationPage extends OperationCheck<ProviderDocumentationPage> {

    public static final String RULE = "team view provider documentation page";

    private final AuthenticatedUser authenticatedUser;

    private final MembershipService membershipService;

    public TeamViewProviderDocumentationPage(AuthenticatedUser authenticatedUser, MembershipService membershipService) {
        this.authenticatedUser = authenticatedUser;
        this.membershipService = membershipService;
    }

    @Override
    public boolean ok(ProviderDocumentationPage page, RequestScope requestScope, Optional<ChangeSpec> optional) {
        return page != null && page.getDocumentation() != null && TeamViewProviderDocumentation.mayRead(
                page.getDocumentation().getVersion(), requestScope, authenticatedUser, membershipService);
    }
}
