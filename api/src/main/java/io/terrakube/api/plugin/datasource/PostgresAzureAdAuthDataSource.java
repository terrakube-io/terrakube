package io.terrakube.api.plugin.datasource;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.identity.DefaultAzureCredentialBuilder;
import lombok.extern.slf4j.Slf4j;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;

/**
 * Connects to Azure Database for PostgreSQL with a short-lived Microsoft Entra ID access token instead of a
 * static password. The token comes from {@code DefaultAzureCredential}, so AKS Workload Identity, managed
 * identities and service principals all work without storing a database password.
 */
@Slf4j
public class PostgresAzureAdAuthDataSource extends PGSimpleDataSource {

    static final String AZURE_POSTGRESQL_SCOPE = "https://ossrdbms-aad.database.windows.net/.default";
    static final Duration TOKEN_REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final Duration TOKEN_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String INVALID_AUTHORIZATION_SQL_STATE_CLASS = "28";

    private final transient TokenCredential tokenCredential;
    private final transient Clock clock;
    private transient AccessToken accessToken;

    public PostgresAzureAdAuthDataSource(String azureClientId) {
        this(defaultAzureCredential(azureClientId), Clock.systemUTC());
    }

    PostgresAzureAdAuthDataSource(TokenCredential tokenCredential, Clock clock) {
        this.tokenCredential = tokenCredential;
        this.clock = clock;
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        String token = getAccessToken();
        try {
            return connect(user, token);
        } catch (SQLException e) {
            if (e.getSQLState() == null || !e.getSQLState().startsWith(INVALID_AUTHORIZATION_SQL_STATE_CLASS)) {
                throw e;
            }
            log.warn("PostgreSQL rejected the Microsoft Entra ID access token, requesting a new token: {}", e.getMessage());
            String refreshedToken = refreshAccessToken(token);
            if (refreshedToken.equals(token)) {
                // The credential handed back the token it had cached, so a second attempt would fail the same way.
                throw e;
            }
            return connect(user, refreshedToken);
        }
    }

    Connection connect(String user, String token) throws SQLException {
        return super.getConnection(user, token);
    }

    synchronized String getAccessToken() throws SQLException {
        if (accessToken == null || isExpiring(accessToken)) {
            accessToken = requestAccessToken();
            log.debug("Got a Microsoft Entra ID access token for PostgreSQL that expires at {}", accessToken.getExpiresAt());
        }
        return accessToken.getToken();
    }

    /**
     * Drops the cached token if it is still the one PostgreSQL rejected and returns a current token. Connections that
     * fail with the same token at the same time therefore request a single new token.
     */
    synchronized String refreshAccessToken(String rejectedToken) throws SQLException {
        if (accessToken != null && accessToken.getToken().equals(rejectedToken)) {
            accessToken = null;
        }
        return getAccessToken();
    }

    private boolean isExpiring(AccessToken token) {
        return token.getExpiresAt() == null
                || !OffsetDateTime.now(clock).plus(TOKEN_REFRESH_MARGIN).isBefore(token.getExpiresAt());
    }

    private AccessToken requestAccessToken() throws SQLException {
        AccessToken token;
        try {
            token = tokenCredential
                    .getToken(new TokenRequestContext().addScopes(AZURE_POSTGRESQL_SCOPE))
                    .block(TOKEN_REQUEST_TIMEOUT);
        } catch (RuntimeException e) {
            throw new SQLException("Unable to get a Microsoft Entra ID access token for PostgreSQL: " + e.getMessage(), e);
        }
        if (token == null || token.getToken() == null || token.getToken().isBlank()) {
            throw new SQLException("Unable to get a Microsoft Entra ID access token for PostgreSQL: no token was returned");
        }
        return token;
    }

    private static TokenCredential defaultAzureCredential(String azureClientId) {
        DefaultAzureCredentialBuilder builder = new DefaultAzureCredentialBuilder();
        if (azureClientId != null && !azureClientId.isBlank()) {
            String clientId = azureClientId.trim();
            builder.managedIdentityClientId(clientId)
                    .workloadIdentityClientId(clientId);
        }
        return builder.build();
    }
}
