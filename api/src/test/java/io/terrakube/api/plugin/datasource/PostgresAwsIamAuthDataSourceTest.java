package io.terrakube.api.plugin.datasource;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class PostgresAwsIamAuthDataSourceTest {

    @Test
    void setRegionUsesExplicitConfiguredRegion() {
        PostgresAwsIamAuthDataSource dataSource = new PostgresAwsIamAuthDataSource(mock(AwsCredentialsProvider.class));
        dataSource.setRegion("eu-central-1");

        assertEquals(Region.EU_CENTRAL_1, dataSource.getAwsRegion());
    }

    @Test
    void setRegionFallsBackToDefaultChainWhenUnsetSentinelProvided() {
        String previousAwsRegion = System.getProperty("aws.region");
        System.setProperty("aws.region", "us-west-2");
        try {
            PostgresAwsIamAuthDataSource dataSource = new PostgresAwsIamAuthDataSource(mock(AwsCredentialsProvider.class));
            dataSource.setRegion(PostgresAwsIamAuthDataSource.UNSET_REGION_SENTINEL);

            assertEquals(Region.US_WEST_2, dataSource.getAwsRegion());
        } finally {
            if (previousAwsRegion == null) {
                System.clearProperty("aws.region");
            } else {
                System.setProperty("aws.region", previousAwsRegion);
            }
        }
    }
}
