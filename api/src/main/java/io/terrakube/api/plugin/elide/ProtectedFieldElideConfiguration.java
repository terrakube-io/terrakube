package io.terrakube.api.plugin.elide;

import com.yahoo.elide.Elide;
import com.yahoo.elide.ElideSettings.ElideSettingsBuilder;
import com.yahoo.elide.ElideSettings;
import com.yahoo.elide.RefreshableElide;
import com.yahoo.elide.core.TransactionRegistry;
import com.yahoo.elide.core.datastore.DataStore;
import com.yahoo.elide.core.dictionary.EntityDictionary;
import com.yahoo.elide.core.utils.ClassScanner;
import com.yahoo.elide.graphql.GraphQLSettingsBuilderCustomizer;
import com.yahoo.elide.jsonapi.JsonApiSettingsBuilderCustomizer;

import io.terrakube.api.rs.checks.project.PolicyProjectAccess;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Installs {@link ProtectedFieldQueryGuard} in both Elide endpoints.
 * <ul>
 *     <li>The JSON:API and GraphQL filter dialects are replaced with {@link GuardedRsqlFilterDialect}, the RSQL
 *     dialect the auto-configuration sets, so every filter is checked as it is parsed.</li>
 *     <li>Elide's auto-configured {@link RefreshableElide} is replaced with one whose request handlers load through
 *     {@link ProtectedFieldGuardDataStore}. Elide builds it exactly as the auto-configuration does; only
 *     {@link Elide#getDataStore()}, which the JSON:API and GraphQL handlers open their transactions on, is
 *     wrapped.</li>
 * </ul>
 */
@Configuration
public class ProtectedFieldElideConfiguration {

    @Bean
    public JsonApiSettingsBuilderCustomizer guardedJsonApiFilterDialects(EntityDictionary dictionary) {
        GuardedRsqlFilterDialect dialect = new GuardedRsqlFilterDialect(dictionary);
        return builder -> builder
                .joinFilterDialects(dialects -> {
                    dialects.clear();
                    dialects.add(dialect);
                })
                .subqueryFilterDialects(dialects -> {
                    dialects.clear();
                    dialects.add(dialect);
                });
    }

    @Bean
    public GraphQLSettingsBuilderCustomizer guardedGraphQlFilterDialect(EntityDictionary dictionary) {
        GuardedRsqlFilterDialect dialect = new GuardedRsqlFilterDialect(dictionary);
        return builder -> builder.filterDialect(dialect);
    }

    @Bean
    public RefreshableElide refreshableElide(ElideSettingsBuilder elideSettingsBuilder, EntityDictionary dictionary,
                                             TransactionRegistry transactionRegistry, PolicyProjectAccess access) {
        return new RefreshableElide(new ProtectedFieldGuardElide(elideSettingsBuilder.build(), transactionRegistry,
                dictionary.getScanner(), access));
    }

    static final class ProtectedFieldGuardElide extends Elide {

        private final DataStore guardedDataStore;

        ProtectedFieldGuardElide(ElideSettings settings, TransactionRegistry transactionRegistry,
                                 ClassScanner scanner, PolicyProjectAccess access) {
            super(settings, transactionRegistry, scanner, true);
            this.guardedDataStore = new ProtectedFieldGuardDataStore(super.getDataStore(), access);
        }

        @Override
        public DataStore getDataStore() {
            return guardedDataStore;
        }
    }
}
