package io.terrakube.api.plugin.storage.configuration;

import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.aws.AwsStorageTypeProperties;
import io.terrakube.api.plugin.storage.aws.AwsStorageTypeServiceImpl;
import io.terrakube.api.plugin.storage.azure.AzureStorageTypeProperties;
import io.terrakube.api.plugin.storage.gcp.GcpStorageTypeProperties;
import io.terrakube.api.plugin.streaming.StreamingService;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class StorageClientResilienceTest {

    @Test
    void buildsOverrideConfigFromProperties() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setApiCallTimeoutSeconds(10);
        props.setApiCallAttemptTimeoutSeconds(3);
        props.setMaxRetryAttempts(2);

        ClientOverrideConfiguration config = StorageTypeAutoConfiguration.storageClientOverride(props);

        assertEquals(Duration.ofSeconds(10), config.apiCallTimeout().orElseThrow());
        assertEquals(Duration.ofSeconds(3), config.apiCallAttemptTimeout().orElseThrow());
        RetryPolicy retryPolicy = config.retryPolicy().orElseThrow();
        assertEquals(2, retryPolicy.numRetries().intValue());
    }

    @Test
    void defaultsAreConservativeWhenPropertiesUnset() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();

        assertEquals(10, props.getApiCallTimeoutSeconds());
        assertEquals(3, props.getApiCallAttemptTimeoutSeconds());
        assertEquals(2, props.getMaxRetryAttempts());
    }

    @Test
    void s3ServiceConfigurationDefaultsPreserveCurrentBehavior() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();

        S3Configuration config = StorageTypeAutoConfiguration.s3ServiceConfiguration(props);

        assertEquals("auto", props.getEndpointRegion());
        assertTrue(config.pathStyleAccessEnabled());
        assertTrue(config.chunkedEncodingEnabled());
    }

    @Test
    void s3ServiceConfigurationHonorsS3CompatibleOverrides() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setEndpointRegion("us-east-1");
        props.setChunkedEncodingEnabled(false);

        S3Configuration config = StorageTypeAutoConfiguration.s3ServiceConfiguration(props);

        assertEquals("us-east-1", props.getEndpointRegion());
        assertFalse(config.chunkedEncodingEnabled());
        assertTrue(config.pathStyleAccessEnabled());
    }

    @Test
    void s3ServiceConfigurationHonorsDisabledPathStyleAccess() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setPathStyleAccessEnabled(false);

        S3Configuration config = StorageTypeAutoConfiguration.s3ServiceConfiguration(props);

        assertFalse(config.pathStyleAccessEnabled());
    }

    @Test
    void s3ServiceConfigurationLeavesChecksumBehaviorToClient() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setChecksumValidationEnabled(false);

        S3Configuration config = StorageTypeAutoConfiguration.s3ServiceConfiguration(props);

        // The SDK refuses to build a client when checksum behavior is set on both S3Configuration
        // and the client (#3528), so it must stay unset here.
        assertNull(config.toBuilder().checksumValidationEnabled());
    }

    @Test
    void s3CompatibleClientBuildsWithChecksumValidationEnabled() {
        AwsStorageTypeProperties props = s3CompatibleProps();

        try (S3Client client = StorageTypeAutoConfiguration.s3CompatibleClient(props,
                StorageTypeAutoConfiguration.storageClientOverride(props))) {
            assertEquals(RequestChecksumCalculation.WHEN_REQUIRED,
                    client.serviceClientConfiguration().requestChecksumCalculation());
            assertEquals(ResponseChecksumValidation.WHEN_SUPPORTED,
                    client.serviceClientConfiguration().responseChecksumValidation());
        }
    }

    @Test
    void s3CompatibleClientBuildsWithChecksumValidationDisabled() {
        AwsStorageTypeProperties props = s3CompatibleProps();
        props.setChecksumValidationEnabled(false);

        try (S3Client client = StorageTypeAutoConfiguration.s3CompatibleClient(props,
                StorageTypeAutoConfiguration.storageClientOverride(props))) {
            assertEquals(RequestChecksumCalculation.WHEN_REQUIRED,
                    client.serviceClientConfiguration().requestChecksumCalculation());
            assertEquals(ResponseChecksumValidation.WHEN_REQUIRED,
                    client.serviceClientConfiguration().responseChecksumValidation());
        }
    }

    @Test
    void s3CompatibleClientSupportsDefaultCredentialChainWithCustomEndpoint() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setEndpoint("https://bucket.vpce-1234.s3.us-east-1.vpce.amazonaws.com");
        props.setEndpointRegion("us-east-1");
        props.setEnableRoleAuthentication(true);

        try (S3Client client = StorageTypeAutoConfiguration.s3CompatibleClient(props,
                StorageTypeAutoConfiguration.storageClientOverride(props))) {
            assertEquals(URI.create("https://bucket.vpce-1234.s3.us-east-1.vpce.amazonaws.com"),
                    client.serviceClientConfiguration().endpointOverride().orElseThrow());
            assertInstanceOf(DefaultCredentialsProvider.class,
                    client.serviceClientConfiguration().credentialsProvider());
        }
    }

    @Test
    void s3CompatibleClientUsesDefaultCredentialChainWhenKeysAreBlank() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setEndpoint("https://s3.us-east-1.amazonaws.com");
        props.setEndpointRegion("us-east-1");
        props.setAccessKey("");
        props.setSecretKey("");

        try (S3Client client = StorageTypeAutoConfiguration.s3CompatibleClient(props,
                StorageTypeAutoConfiguration.storageClientOverride(props))) {
            assertInstanceOf(DefaultCredentialsProvider.class,
                    client.serviceClientConfiguration().credentialsProvider());
        }
    }

    @Test
    void terraformOutputBuildsAwsStorageWithoutStaticKeys() {
        StorageTypeAutoConfiguration config = new StorageTypeAutoConfiguration();
        StorageTypeProperties storageProps = new StorageTypeProperties();
        storageProps.setType(StorageTypeEnum.AWS);

        AwsStorageTypeProperties awsProps = new AwsStorageTypeProperties();
        awsProps.setBucketName("test-bucket");
        awsProps.setRegion("us-east-1");
        awsProps.setAccessKey("");
        awsProps.setSecretKey("");
        awsProps.setEndpoint("");

        StorageTypeService service = config.terraformOutput(
                mock(StreamingService.class),
                storageProps,
                new AzureStorageTypeProperties(),
                awsProps,
                new GcpStorageTypeProperties(),
                mock(StorageRetryMetrics.class));

        assertInstanceOf(AwsStorageTypeServiceImpl.class, service);
    }

    @Test
    void terraformOutputRejectsIncompleteStaticAwsCredentials() {
        StorageTypeAutoConfiguration config = new StorageTypeAutoConfiguration();
        StorageTypeProperties storageProps = new StorageTypeProperties();
        storageProps.setType(StorageTypeEnum.AWS);

        AwsStorageTypeProperties awsProps = new AwsStorageTypeProperties();
        awsProps.setBucketName("test-bucket");
        awsProps.setRegion("us-east-1");
        awsProps.setAccessKey("AKIA_ONLY");
        awsProps.setSecretKey("");

        StreamingService streamingService = mock(StreamingService.class);
        AzureStorageTypeProperties azureProps = new AzureStorageTypeProperties();
        GcpStorageTypeProperties gcpProps = new GcpStorageTypeProperties();
        StorageRetryMetrics retryMetrics = mock(StorageRetryMetrics.class);

        assertThrows(IllegalStateException.class, () -> config.terraformOutput(
                streamingService, storageProps, azureProps, awsProps, gcpProps, retryMetrics));
    }

    @Test
    void awsCredentialsProviderSelectsDefaultOrStaticProvider() {
        AwsCredentialsProvider defaultProvider = mock(AwsCredentialsProvider.class);

        AwsStorageTypeProperties roleAuthProps = new AwsStorageTypeProperties();
        roleAuthProps.setEnableRoleAuthentication(true);
        roleAuthProps.setAccessKey("AKIA_IGNORED");
        roleAuthProps.setSecretKey("SECRET_IGNORED");
        assertSame(defaultProvider,
                StorageTypeAutoConfiguration.awsCredentialsProvider(roleAuthProps, () -> defaultProvider));

        AwsStorageTypeProperties blankProps = new AwsStorageTypeProperties();
        assertSame(defaultProvider,
                StorageTypeAutoConfiguration.awsCredentialsProvider(blankProps, () -> defaultProvider));

        AwsStorageTypeProperties staticProps = new AwsStorageTypeProperties();
        staticProps.setAccessKey("AKIA_STATIC");
        staticProps.setSecretKey("SECRET_STATIC");
        AwsCredentialsProvider resolved =
                StorageTypeAutoConfiguration.awsCredentialsProvider(staticProps, () -> defaultProvider);
        assertInstanceOf(StaticCredentialsProvider.class, resolved);
        assertEquals("AKIA_STATIC", resolved.resolveCredentials().accessKeyId());
    }

    @Test
    void awsRegionFallsBackToDefaultChainOrFailsClearly() {
        assertEquals(Region.EU_WEST_1,
                StorageTypeAutoConfiguration.awsRegion(" eu-west-1 ", () -> Region.US_EAST_1));
        assertEquals(Region.US_WEST_2,
                StorageTypeAutoConfiguration.awsRegion("", () -> Region.US_WEST_2));

        java.util.function.Supplier<Region> failingRegion = () -> {
            throw SdkClientException.create("No region");
        };
        assertThrows(IllegalStateException.class,
                () -> StorageTypeAutoConfiguration.awsRegion(null, failingRegion));
    }

    @Test
    void realAwsPresignerUsesVirtualHostedStyleWhenEndpointIsUnset() {
        StorageTypeProperties storageProps = new StorageTypeProperties();
        storageProps.setType(StorageTypeEnum.AWS);
        AwsStorageTypeProperties awsProps = new AwsStorageTypeProperties();
        awsProps.setRegion("us-east-1");
        awsProps.setBucketName("virtual-hosted-bucket");
        awsProps.setAccessKey("AKIAIOSFODNN7EXAMPLE");
        awsProps.setSecretKey("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY");
        awsProps.setPathStyleAccessEnabled(true); // ignored for real AWS S3 presigner when endpoint is unset

        StorageTypeService service = new StorageTypeAutoConfiguration().terraformOutput(
                mock(StreamingService.class),
                storageProps,
                new AzureStorageTypeProperties(),
                awsProps,
                new GcpStorageTypeProperties(),
                new StorageRetryMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));

        AwsStorageTypeServiceImpl awsService = assertInstanceOf(AwsStorageTypeServiceImpl.class, service);
        var url = awsService.generateArtifactUploadUrl("org1", "ws1", 42, "step1", Duration.ofMinutes(5))
                .orElseThrow().url();
        assertTrue(url.startsWith("https://virtual-hosted-bucket.s3."),
                "Expected virtual-hosted URL for real AWS S3, got: " + url);
    }

    private static AwsStorageTypeProperties s3CompatibleProps() {
        AwsStorageTypeProperties props = new AwsStorageTypeProperties();
        props.setEndpoint("http://localhost:9000");
        props.setAccessKey("minio");
        props.setSecretKey("minio123");
        props.setChecksumValidationEnabled(true);
        return props;
    }
}
