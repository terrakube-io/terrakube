package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.token.login.DexExchangeClient.Grant;
import io.terrakube.api.plugin.token.login.DexIdentity;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.util.Base64;
import java.util.List;
import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpGrantsTest {
    private static final String SESSION = "session";
    private static final String CLIENT = "client";
    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
    private final JdbcTemplate db = new JdbcTemplate(database);
    private final String secret = randomSecret();
    private final long expires = McpGrants.now() + 300;
    private McpGrants grants;

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private McpGrants replica(String key) {
        return new McpGrants(db, new ObjectMapper(), new PublicUrls("", "api.example.com", "", ""),
                key, "pat", "internal");
    }

    private Liquibase migrations() throws Exception {
        return new Liquibase("db/changelog/local/changelog-2.35.0-mcp.xml",
                new ClassLoaderResourceAccessor(), new JdbcConnection(database.getConnection()));
    }

    @BeforeEach
    void setUp() throws Exception {
        try (var migration = migrations()) {
            migration.update(1, new Contexts(), new liquibase.LabelExpression());
        }
        grants = replica(secret);
    }

    @AfterEach
    void shutdown() {
        database.shutdown();
    }

    @Test
    void resetRemovesOnlyPreviewRowsAndSurvivesRestart() throws Exception {
        db.update("insert into mcp_grant(grant_hash, grant_kind, payload, expires_at) values (?,?,?,?)",
                "old", CLIENT, "preview", expires);
        assertThat(grants.capacity(CLIENT, 1)).isFalse();
        String session = grants.save(SESSION, CLIENT, expires);
        try (var migration = migrations()) {
            migration.update(new Contexts());
        }
        assertThat(grants.capacity(CLIENT, 1)).isTrue();
        String registration = grants.save(CLIENT, "app", expires);
        try (var migration = migrations()) {
            migration.update(new Contexts());
        }
        replica(secret).checkSession(session);
        assertThat(grants.get(CLIENT, registration, String.class)).isEqualTo("app");
    }

    @Test
    void replicasShareKeysAndRejectInvalidOrExpiredGrants() throws Exception {
        var second = replica(secret);
        var other = replica(randomSecret());
        String session = grants.save(SESSION, CLIENT, expires);
        grants.save(SESSION, CLIENT, expires);
        var rows = db.queryForList("select payload from mcp_grant", String.class);
        assertThat(rows).hasSize(2).doesNotHaveDuplicates().allSatisfy(row ->
                assertThat(row).startsWith("v2:").doesNotContain(CLIENT));
        var identity = new DexIdentity("test@example.com", "Test", List.of());
        var jwt = grants.issue(new Grant(identity, "subject", null), CLIENT, session, expires);
        assertThat(second.verify(jwt).getSubject()).isEqualTo("subject");
        assertThatThrownBy(() -> other.verify(jwt)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> other.checkSession(session)).isInstanceOf(IllegalArgumentException.class);
        String expired = grants.save("consent", CLIENT, McpGrants.now() - 1);
        assertThatThrownBy(() -> second.get("consent", expired, String.class)).isInstanceOf(IllegalArgumentException.class);
        for (String invalid : List.of(rows.getFirst() + "AA", "v2:broken", "preview")) {
            db.update("update mcp_grant set payload=?", invalid);
            assertThatThrownBy(() -> second.checkSession(session)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
