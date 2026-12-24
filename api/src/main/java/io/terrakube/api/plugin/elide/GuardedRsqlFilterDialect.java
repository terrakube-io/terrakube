package io.terrakube.api.plugin.elide;

import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.filter.dialect.ParseException;
import com.yahoo.elide.core.filter.dialect.RSQLFilterDialect;
import com.yahoo.elide.core.filter.dialect.graphql.FilterDialect;
import com.yahoo.elide.core.filter.dialect.jsonapi.JoinFilterDialect;
import com.yahoo.elide.core.filter.dialect.jsonapi.SubqueryFilterDialect;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.request.Attribute;
import com.yahoo.elide.core.type.Type;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The RSQL filter dialect of the JSON:API and GraphQL endpoints, with every parsed filter passed to
 * {@link ProtectedFieldQueryGuard#checkRequestFilter}. It sees the filter exactly as the caller wrote it, before
 * Elide adds permission filters.
 */
public class GuardedRsqlFilterDialect implements FilterDialect, JoinFilterDialect, SubqueryFilterDialect {

    private final RSQLFilterDialect delegate;
    private final EntityDictionary dictionary;

    public GuardedRsqlFilterDialect(EntityDictionary dictionary) {
        this.delegate = RSQLFilterDialect.builder().dictionary(dictionary).build();
        this.dictionary = dictionary;
    }

    @Override
    public FilterExpression parse(Type<?> entityClass, Set<Attribute> attributes, String filterText,
                                  String apiVersion) throws ParseException {
        return checked(delegate.parse(entityClass, attributes, filterText, apiVersion));
    }

    @Override
    public FilterExpression parseGlobalExpression(String path, Map<String, List<String>> filterParams,
                                                  String apiVersion) throws ParseException {
        return checked(delegate.parseGlobalExpression(path, filterParams, apiVersion));
    }

    @Override
    public Map<String, FilterExpression> parseTypedExpression(String path, Map<String, List<String>> filterParams,
                                                              String apiVersion) throws ParseException {
        Map<String, FilterExpression> expressions = delegate.parseTypedExpression(path, filterParams, apiVersion);
        expressions.values().forEach(this::checked);
        return expressions;
    }

    private FilterExpression checked(FilterExpression expression) {
        ProtectedFieldQueryGuard.checkRequestFilter(expression, dictionary);
        return expression;
    }
}
