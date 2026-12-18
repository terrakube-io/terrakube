package io.terrakube.api.rs.checks.workspace;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.Path;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.filter.predicates.FalsePredicate;
import com.yahoo.elide.core.filter.predicates.FilterPredicate;
import com.yahoo.elide.core.filter.predicates.InPredicate;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.FilterExpressionCheck;
import com.yahoo.elide.core.type.Type;
import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.rs.workspace.favorite.WorkspaceFavorite;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * A caller reads and deletes their own favorites, and no one else's, superusers included: a star is a personal
 * choice. Internal tokens act for no user and have none.
 */
@SecurityCheck(WorkspaceFavoriteOwner.RULE)
public class WorkspaceFavoriteOwner extends FilterExpressionCheck<WorkspaceFavorite> {

    public static final String RULE = "workspace favorite owner";

    private final AuthenticatedUser authenticatedUser;

    public WorkspaceFavoriteOwner(AuthenticatedUser authenticatedUser) {
        this.authenticatedUser = authenticatedUser;
    }

    @Override
    public FilterExpression getFilterExpression(Type<?> entityClass, RequestScope requestScope) {
        String email = callerEmail(requestScope);
        if (email == null) {
            return new FalsePredicate(path(entityClass, requestScope, "id"));
        }
        return new InPredicate(path(entityClass, requestScope, "userId"), email);
    }

    @Override
    public boolean applyPredicateToObject(WorkspaceFavorite favorite, FilterPredicate predicate,
                                          RequestScope requestScope) {
        String email = callerEmail(requestScope);
        return email != null && email.equals(favorite.getUserId());
    }

    private String callerEmail(RequestScope requestScope) {
        if (requestScope.getUser() == null
                || !(requestScope.getUser().getPrincipal() instanceof JwtAuthenticationToken jwt)
                || InternalTokenClassifier.classify(jwt.getTokenAttributes()) != InternalTokenType.NOT_INTERNAL) {
            return null;
        }
        String email = authenticatedUser.getEmail(requestScope.getUser());
        return email == null || email.isBlank() ? null : email;
    }

    private static Path path(Type<?> entityClass, RequestScope requestScope, String field) {
        return new Path(entityClass, ((com.yahoo.elide.core.RequestScope) requestScope).getDictionary(), field);
    }
}
