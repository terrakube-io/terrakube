package io.terrakube.api.rs.checks.module;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.Path;
import com.yahoo.elide.core.filter.expression.AndFilterExpression;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.filter.predicates.FilterPredicate;
import com.yahoo.elide.core.filter.predicates.InPredicate;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.FilterExpressionCheck;
import com.yahoo.elide.core.type.Type;
import io.terrakube.api.rs.module.ModuleShare;

import java.util.List;

/** The registry sees grants only while both organizations are enabled. */
@SecurityCheck(ModuleShareEnabled.RULE)
public class ModuleShareEnabled extends FilterExpressionCheck<ModuleShare> {
    public static final String RULE = "module share enabled";

    @Override
    public FilterExpression getFilterExpression(Type<?> type, RequestScope scope) {
        // Filter disabled consumers before the page boundary. The private formula is deliberately
        // absent from the Elide dictionary, so it cannot be selected or filtered by callers.
        Path disabled = new Path(List.of(new Path.PathElement(ModuleShare.class, Boolean.class, "consumerDisabled")));
        Path owner = new Path(type, coreScope(scope).getDictionary(), "module.organization.disabled");
        return new AndFilterExpression(new InPredicate(owner, false), new InPredicate(disabled, false));
    }

    @Override
    public boolean applyPredicateToObject(ModuleShare share, FilterPredicate predicate, RequestScope scope) {
        if (share == null || share.getModule() == null || share.getConsumerId() == null
                || !Boolean.FALSE.equals(share.getConsumerDisabled())) {
            return false;
        }
        var owner = share.getModule().getOrganization();
        return owner != null && owner.getId() != null && !owner.isDisabled()
                && !share.getConsumerId().equals(owner.getId().toString());
    }
}
