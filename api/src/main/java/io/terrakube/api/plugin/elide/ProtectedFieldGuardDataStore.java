package io.terrakube.api.plugin.elide;

import com.yahoo.elide.core.RequestScope;
import com.yahoo.elide.core.datastore.DataStore;
import com.yahoo.elide.core.datastore.DataStoreIterable;
import com.yahoo.elide.core.datastore.DataStoreTransaction;
import com.yahoo.elide.core.datastore.wrapped.TransactionWrapper;
import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.request.EntityProjection;
import com.yahoo.elide.core.request.Relationship;

import io.terrakube.api.rs.checks.project.PolicyProjectAccess;

import java.io.Serializable;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Applies {@link ProtectedFieldQueryGuard#checkLoad} to every load, root or nested, for JSON:API and GraphQL alike.
 *
 * <p>It wraps the store Elide hands to its request handlers, which is Elide's in-memory store around the JPA store.
 * Sitting above the in-memory store matters: that store moves a filter or a sort out of the JPA store's sight when it
 * must run in memory (a computed attribute, new resources in the request). Here the guard sees each projection
 * whole: the caller's sort as Elide parsed it, and the filter with Elide's permission filter added.
 */
public class ProtectedFieldGuardDataStore implements DataStore {

    private final DataStore delegate;

    private final PolicyProjectAccess access;

    public ProtectedFieldGuardDataStore(DataStore delegate, PolicyProjectAccess access) {
        this.access = access;
        this.delegate = delegate;
    }

    @Override
    public void populateEntityDictionary(EntityDictionary dictionary) {
        delegate.populateEntityDictionary(dictionary);
    }

    @Override
    public DataStoreTransaction beginTransaction() {
        return new GuardedTransaction(delegate.beginTransaction());
    }

    @Override
    public DataStoreTransaction beginReadTransaction() {
        return new GuardedTransaction(delegate.beginReadTransaction());
    }

    final class GuardedTransaction extends TransactionWrapper {

        // A preflight repeats the same project filter for each policy set and its children.
        private final Set<UUID> readableProjects = new HashSet<>();

        private void checkLoad(EntityProjection projection, RequestScope scope) {
            var projects = ProtectedFieldQueryGuard.checkLoad(projection, scope.getDictionary());
            if (projects.isEmpty() || readableProjects.containsAll(projects)) {
                return;
            }
            if (!access.canReadAll(scope.getUser(), projects)) {
                throw new BadRequestException("Invalid policy project filter");
            }
            readableProjects.addAll(projects);
        }

        GuardedTransaction(DataStoreTransaction tx) {
            super(tx);
        }

        @Override
        public <T> T loadObject(EntityProjection projection, Serializable id, RequestScope scope) {
            checkLoad(projection, scope);
            return super.loadObject(projection, id, scope);
        }

        @Override
        public <T> DataStoreIterable<T> loadObjects(EntityProjection projection, RequestScope scope) {
            checkLoad(projection, scope);
            return super.loadObjects(projection, scope);
        }

        @Override
        public <T, R> DataStoreIterable<R> getToManyRelation(DataStoreTransaction relationTx, T entity,
                                                             Relationship relationship, RequestScope scope) {
            checkLoad(relationship.getProjection(), scope);
            return super.getToManyRelation(relationTx, entity, relationship, scope);
        }

        @Override
        public <T, R> R getToOneRelation(DataStoreTransaction relationTx, T entity,
                                         Relationship relationship, RequestScope scope) {
            checkLoad(relationship.getProjection(), scope);
            return super.getToOneRelation(relationTx, entity, relationship, scope);
        }
    }
}
