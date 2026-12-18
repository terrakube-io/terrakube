package io.terrakube.api.plugin.datasource;

import lombok.extern.slf4j.Slf4j;
import org.postgresql.ds.PGSimpleDataSource;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.services.rds.RdsUtilities;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

@Slf4j
public class PostgresAwsIamAuthDataSource extends PGSimpleDataSource {

    static final String UNSET_REGION_SENTINEL = "aws-region-not-set";
    private static final long TOKEN_EXPIRY_TIME = 5L * 60L * 1000L;

    private transient AwsCredentialsProvider credentialsProvider;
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
        setRegion(region, () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
    }

    void setRegion(String region, Supplier<Region> defaultRegionSupplier) {
        if (region != null && !region.isBlank() && !UNSET_REGION_SENTINEL.equals(region.trim())) {
            this.awsRegion = Region.of(region.trim());
            return;
        }
        try {
            Region resolved = defaultRegionSupplier.get();
            if (resolved == null) {
                throw new IllegalStateException("No AWS region configured for RDS IAM authentication; set DatasourceAwsRegion or AWS_REGION");
            }
            this.awsRegion = resolved;
        } catch (SdkClientException e) {
            throw new IllegalStateException("No AWS region configured for RDS IAM authentication; set DatasourceAwsRegion or AWS_REGION", e);
        }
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

        if (awsRegion == null) {
            setRegion(null);
        }
        if (credentialsProvider == null) {
            credentialsProvider = DefaultCredentialsProvider.builder().build();
        }
        RdsUtilities rdsUtilities = RdsUtilities.builder()
                .region(awsRegion)
                .credentialsProvider(credentialsProvider)
                .build();

        authToken = rdsUtilities.generateAuthenticationToken(r -> r
                .hostname(getServerNames()[0])
                .port(getPortNumbers()[0])
                .username(getUser())
                .region(awsRegion)
                .build()
        );

        lastTokenRefresh = System.currentTimeMillis();
    }
}
