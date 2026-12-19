package io.terrakube.api.plugin.elide;

import com.yahoo.elide.core.RequestScope;
import com.yahoo.elide.core.datastore.DataStore;
import com.yahoo.elide.core.datastore.DataStoreIterable;
import com.yahoo.elide.core.datastore.DataStoreTransaction;
import com.yahoo.elide.core.datastore.wrapped.TransactionWrapper;
import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.request.EntityProjection;
import com.yahoo.elide.core.request.Relationship;

import java.io.Serializable;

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

    public ProtectedFieldGuardDataStore(DataStore delegate) {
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

    static final class GuardedTransaction extends TransactionWrapper {

        GuardedTransaction(DataStoreTransaction tx) {
            super(tx);
        }

        @Override
        public <T> T loadObject(EntityProjection projection, Serializable id, RequestScope scope) {
            ProtectedFieldQueryGuard.checkLoad(projection, scope.getDictionary());
            return super.loadObject(projection, id, scope);
        }

        @Override
        public <T> DataStoreIterable<T> loadObjects(EntityProjection projection, RequestScope scope) {
            ProtectedFieldQueryGuard.checkLoad(projection, scope.getDictionary());
            return super.loadObjects(projection, scope);
        }

        @Override
        public <T, R> DataStoreIterable<R> getToManyRelation(DataStoreTransaction relationTx, T entity,
                                                             Relationship relationship, RequestScope scope) {
            ProtectedFieldQueryGuard.checkLoad(relationship.getProjection(), scope.getDictionary());
            return super.getToManyRelation(relationTx, entity, relationship, scope);
        }

        @Override
        public <T, R> R getToOneRelation(DataStoreTransaction relationTx, T entity,
                                         Relationship relationship, RequestScope scope) {
            ProtectedFieldQueryGuard.checkLoad(relationship.getProjection(), scope.getDictionary());
            return super.getToOneRelation(relationTx, entity, relationship, scope);
        }
    }
}
