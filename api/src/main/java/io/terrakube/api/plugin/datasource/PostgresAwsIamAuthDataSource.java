package io.terrakube.api.plugin.datasource;

import io.terrakube.api.plugin.storage.aws.AwsStorageClients;
import lombok.extern.slf4j.Slf4j;
import org.postgresql.ds.PGSimpleDataSource;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsUtilities;

import java.sql.Connection;
import java.sql.SQLException;

@Slf4j
public class PostgresAwsIamAuthDataSource extends PGSimpleDataSource {

    static final String UNSET_REGION_SENTINEL = "aws-region-not-set";
    private static final long TOKEN_EXPIRY_TIME = 5L * 60L * 1000L;

    private final AwsCredentialsProvider credentialsProvider;
    private Region awsRegion;
    private String authToken;
    private long lastTokenRefresh = 0;

    public PostgresAwsIamAuthDataSource() {
        this(DefaultCredentialsProvider.builder().build());
    }

    PostgresAwsIamAuthDataSource(AwsCredentialsProvider credentialsProvider) {
        this.credentialsProvider = credentialsProvider;
    }

    public void setRegion(String region) {
        String effectiveRegion = (region == null || region.isBlank() || UNSET_REGION_SENTINEL.equals(region.trim()))
                ? null
                : region;
        this.awsRegion = AwsStorageClients.resolveRegion(effectiveRegion);
    }

    Region getAwsRegion() {
        return awsRegion;
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        refreshAuthTokenIfNeeded();

        try {
            return super.getConnection(user, authToken);
        } catch (SQLException e) {
            log.warn("Initial connection attempt failed, refreshing token and retrying...", e);
            refreshAuthToken(); // force refresh
            return super.getConnection(user, authToken);
        }
    }

    private synchronized void refreshAuthTokenIfNeeded() {
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastTokenRefresh > TOKEN_EXPIRY_TIME) {
            refreshAuthToken();
        }
    }

    private synchronized void refreshAuthToken() {
        log.debug("Refreshing Postgres IAM token using AWS SDK");

        Region region = awsRegion != null ? awsRegion : AwsStorageClients.resolveRegion(null);
        RdsUtilities rdsUtilities = RdsUtilities.builder()
                .region(region)
                .credentialsProvider(credentialsProvider)
                .build();

        authToken = rdsUtilities.generateAuthenticationToken(r -> r
                .hostname(getServerNames()[0])
                .port(getPortNumbers()[0])
                .username(getUser())
                .region(region)
                .build()
        );

        lastTokenRefresh = System.currentTimeMillis();
    }
}
