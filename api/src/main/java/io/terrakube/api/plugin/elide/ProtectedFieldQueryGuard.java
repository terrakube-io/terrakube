package io.terrakube.api.plugin.elide;

import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.core.Path;
import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.filter.Operator;
import com.yahoo.elide.core.filter.expression.AndFilterExpression;
import com.yahoo.elide.core.filter.expression.FilterExpression;
import com.yahoo.elide.core.filter.expression.NotFilterExpression;
import com.yahoo.elide.core.filter.expression.OrFilterExpression;
import com.yahoo.elide.core.filter.expression.PredicateExtractionVisitor;
import com.yahoo.elide.core.filter.predicates.FilterPredicate;
import com.yahoo.elide.core.request.EntityProjection;
import com.yahoo.elide.core.request.Sorting;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Decides which filters and sorts the API runs. Filter syntax is checked for every caller.
 * Before loading policy associations, also require read access to every project ID in the filter.
 *
 * <p>Elide checks read permissions per loaded row, after the data store has filtered, sorted and paginated the rows:
 * the permission of a field with its own {@link ReadPermission}, and the permission of every row a filter reaches
 * through a relationship. Only the rows of the collection being loaded are restricted in the query itself. So:
 * <ul>
 *     <li>No filter or sort may use a field with its own {@link ReadPermission}.</li>
 *     <li>No sort may cross a relationship.</li>
 *     <li>A filter may cross a relationship only
 *     <ul>
 *         <li>along to-one relationships to the related row's id, compared for an exact match or for null
 *         ({@code project.id==...}, {@code workspace.project.id=in=(...)}, {@code project.id=isnull=true}): it
 *         compares the reference the loaded row holds;</li>
 *         <li>into a relationship whose rows anyone who reads the source row may read ({@link #SAME_VISIBILITY});</li>
 *         <li>or along a path in {@link #EXACT_MATCH_PATHS}, compared for an exact match and not negated.</li>
 *     </ul></li>
 * </ul>
 *
 * <p>Filters are checked as the API parses them ({@link GuardedRsqlFilterDialect}), before Elide adds the permission
 * filter of the loaded collection, which crosses relationships itself. Sorts and the filters a load finally carries
 * are checked again in the data store ({@link ProtectedFieldGuardDataStore}).
 */
public final class ProtectedFieldQueryGuard {

    static final String FIELD_MESSAGE = "cannot filter or sort on a protected field: ";
    static final String RELATIONSHIP_MESSAGE = "cannot filter or sort across this relationship: ";

    /**
     * Relationships whose rows are readable by anyone who reads the source row, given as {@code type.relationship}.
     * <ul>
     *     <li>{@code workspace.workspaceTag}: a workspace tag is readable exactly when its workspace is
     *     ({@code TeamViewWorkspaceTag} asks {@code WorkspaceCheckSupport.canViewWorkspace}, the in-memory twin of
     *     {@code WorkspaceReadFilter}).</li>
     *     <li>{@code workspace.job}: every reader of a workspace reads its jobs. A member of an organization team
     *     passes {@code team view job}, a member of a team with access to the workspace's project passes
     *     {@code team project limited view job}, and a member of a team with access to the workspace passes
     *     {@code team limited view job}.</li>
     * </ul>
     */
    static final Set<String> SAME_VISIBILITY = Set.of(
            "workspace.workspaceTag",
            "workspace.job");

    /**
     * Whole filter paths, from the loaded collection, that clients use and that may be compared for an exact match
     * ({@code ==} or {@code =in=}, not negated) although their related rows are not readable by every reader of the
     * source row.
     * <ul>
     *     <li>Project preflight and effective variables match the target IDs and scope stored on
     *     attachments, exemptions and references. No attributes of the target project or workspace
     *     are exposed. Keep other child fields, negation and relationship sorting blocked.</li>
     *     <li>{@code workspace.project.ownerTeam}: the inbox limits workspaces to the projects of the caller's
     *     teams.</li>
     *     <li>{@code project_summary.projectAccess.name}: the "My projects" list limits projects to the caller's
     *     teams.</li>
     * </ul>
     */
    static final Set<String> EXACT_MATCH_PATHS = Set.of(
            "policy_set.attachments.project.id",
            "policy_set.exemptions.project.id",
            "collection.reference.project.id",
            "collection.reference.workspace.id",
            "collection.reference.scope",
            "workspace.project.ownerTeam",
            "project_summary.projectAccess.name");

    private static final Set<Operator> REFERENCE_OPERATORS =
            Set.of(Operator.IN, Operator.NOT, Operator.ISNULL, Operator.NOTNULL);

    private ProtectedFieldQueryGuard() {
    }

    /** Checks a filter as the caller wrote it: fields and relationships. */
    public static void checkRequestFilter(FilterExpression filterExpression, EntityDictionary dictionary) {
        if (filterExpression == null) {
            return;
        }
        for (Comparison comparison : comparisons(filterExpression, false, new ArrayList<>())) {
            List<Path.PathElement> elements = comparison.predicate().getPath().getPathElements();
            checkFields(elements, dictionary);
            checkRelationships(elements, comparison, dictionary);
        }
    }

    /** A predicate of a filter, and whether a NOT around it negates it ({@code !=} on a to-many path is one). */
    private record Comparison(FilterPredicate predicate, boolean negated) {
    }

    private static List<Comparison> comparisons(FilterExpression expression, boolean negated, List<Comparison> found) {
        if (expression instanceof FilterPredicate predicate) {
            found.add(new Comparison(predicate, negated));
        } else if (expression instanceof AndFilterExpression and) {
            comparisons(and.getLeft(), negated, found);
            comparisons(and.getRight(), negated, found);
        } else if (expression instanceof OrFilterExpression or) {
            comparisons(or.getLeft(), negated, found);
            comparisons(or.getRight(), negated, found);
        } else if (expression instanceof NotFilterExpression not) {
            comparisons(not.getNegated(), !negated, found);
        } else {
            throw new BadRequestException("cannot filter or sort with this filter expression");
        }
        return found;
    }

    /**
     * Checks a load in the data store. Its filter already holds the permission filter Elide added, which crosses
     * relationships, so check fields and return policy project IDs for authorization before the load.
     */
    public static Set<UUID> checkLoad(EntityProjection projection, EntityDictionary dictionary) {
        if (projection == null) {
            return Set.of();
        }
        FilterExpression filterExpression = projection.getFilterExpression();
        checkSort(projection.getSorting(), dictionary);
        if (filterExpression == null) {
            return Set.of();
        }
        Set<UUID> projects = new HashSet<>();
        for (FilterPredicate predicate : filterExpression.accept(new PredicateExtractionVisitor())) {
            var elements = predicate.getPath().getPathElements();
            checkFields(elements, dictionary);
            if (!elements.isEmpty() && isField(elements.getFirst())
                    && predicate.getOperator() == Operator.IN
                    && POLICY_PROJECT_PATHS.contains(fullPath(elements, dictionary))) {
                for (Object value : predicate.getValues()) {
                    try {
                        projects.add(UUID.fromString(String.valueOf(value)));
                    } catch (IllegalArgumentException invalid) {
                        throw new BadRequestException("Invalid policy project filter");
                    }
                }
            }
        }
        return projects;
    }

    static void checkSort(Sorting sorting, EntityDictionary dictionary) {
        if (sorting == null || sorting.getSortingPaths() == null) {
            return;
        }
        for (Path path : sorting.getSortingPaths().keySet()) {
            checkFields(path.getPathElements(), dictionary);
            checkRelationships(path.getPathElements(), null, dictionary);
        }
    }

    private static void checkFields(List<Path.PathElement> elements, EntityDictionary dictionary) {
        for (Path.PathElement element : elements) {
            if (!isField(element)) {
                continue;
            }
            ReadPermission fieldPermission = dictionary.getAttributeOrRelationAnnotation(
                    element.getType(), ReadPermission.class, element.getFieldName());
            if (fieldPermission != null) {
                throw new BadRequestException(FIELD_MESSAGE + name(element, dictionary));
            }
        }
    }

    /**
     * @param comparison the filter predicate, or {@code null} for a sort, which never compares a reference or a value.
     */
    private static void checkRelationships(List<Path.PathElement> elements, Comparison comparison,
                                           EntityDictionary dictionary) {
        for (int i = 0; i < elements.size(); i++) {
            Path.PathElement element = elements.get(i);
            if (!isField(element) || !dictionary.isRelation(element.getType(), element.getFieldName())) {
                continue;
            }
            if (SAME_VISIBILITY.contains(name(element, dictionary))) {
                continue;
            }
            if (comparison != null && (comparesReference(elements, i, comparison.predicate().getOperator(), dictionary)
                    || isExactMatchPath(elements, comparison, dictionary))) {
                return;
            }
            throw new BadRequestException(RELATIONSHIP_MESSAGE + name(element, dictionary));
        }
    }

    /** True when the path continues from {@code from} along to-one relationships only, to an id or to its end. */
    private static boolean comparesReference(List<Path.PathElement> elements, int from, Operator operator,
                                             EntityDictionary dictionary) {
        if (!REFERENCE_OPERATORS.contains(operator)) {
            return false;
        }
        for (int i = from; i < elements.size(); i++) {
            Path.PathElement element = elements.get(i);
            if (!isField(element)) {
                return false;
            }
            if (dictionary.isRelation(element.getType(), element.getFieldName())) {
                if (!dictionary.getRelationshipType(element.getType(), element.getFieldName()).isToOne()) {
                    return false;
                }
                continue;
            }
            return i == elements.size() - 1
                    && element.getFieldName().equals(dictionary.getIdFieldName(element.getType()));
        }
        return true;
    }

    private static boolean isExactMatchPath(List<Path.PathElement> elements, Comparison comparison,
                                            EntityDictionary dictionary) {
        if (comparison.negated() || comparison.predicate().getOperator() != Operator.IN
                || elements.isEmpty() || !isField(elements.get(0))) {
            return false;
        }
        return EXACT_MATCH_PATHS.contains(fullPath(elements, dictionary));
    }

    private static final Set<String> POLICY_PROJECT_PATHS = Set.of(
            "policy_set.attachments.project.id", "policy_set.exemptions.project.id",
            "policy_attachment.project.id", "policy_exemption.project.id",
            "policy_attachment.project", "policy_exemption.project");

    private static String fullPath(List<Path.PathElement> elements, EntityDictionary dictionary) {
        return dictionary.getJsonAliasFor(elements.get(0).getType()) + "."
                + elements.stream().map(Path.PathElement::getFieldName).collect(Collectors.joining("."));
    }

    private static boolean isField(Path.PathElement element) {
        return element.getType() != null && element.getFieldName() != null && !"this".equals(element.getFieldName());
    }

    private static String name(Path.PathElement element, EntityDictionary dictionary) {
        return dictionary.getJsonAliasFor(element.getType()) + "." + element.getFieldName();
    }
}
